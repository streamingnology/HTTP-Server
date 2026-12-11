/******************************************************************************
|
| Copyright (c) 2018 streamingnology Inc (https://github.com/streamingnology)
|
| This file is part of HTTP Server
|
| Permission is hereby granted, free of charge, to any person obtaining a copy
| of this software and associated documentation files (the "Software"), to deal
| in the Software without restriction, including without limitation the rights
| to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
| copies of the Software, and to permit persons to whom the Software is
| furnished to do so, subject to the following conditions:
|
| The above copyright notice and this permission notice shall be included in all
| opies or substantial portions of the Software.
|
| THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
| MPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
| FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
| AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
| LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
| OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
| OFTWARE.
 ******************************************************************************/

#include "HttpServer.h"

extern "C" {
  #include "Log.h"
}

extern "C" {

  #include <stdio.h>
  #include <stdlib.h>
  #include <string.h>
  #include <sys/types.h>
  #include <sys/stat.h>

#ifdef _WIN32
  #include <winsock2.h>
  #include <ws2tcpip.h>
  #include <windows.h>
  #include <io.h>
  #include <fcntl.h>
  #ifndef S_ISDIR
  #define S_ISDIR(x) (((x) & S_IFMT) == S_IFDIR)
  #endif
#else
  #include <sys/stat.h>
  #include <sys/socket.h>
  #include <signal.h>
  #include <fcntl.h>
  #include <unistd.h>
  #include <dirent.h>
  #include <stdint.h>
  #include <sys/eventfd.h>
#endif

  #include <event2/event.h>
  #include <event2/http.h>
  #include <event2/buffer.h>
  #include <event2/util.h>
  #include <event2/keyvalq_struct.h>

#ifdef EVENT__HAVE_NETINET_IN_H
  #include <netinet/in.h>
  #ifdef _XOPEN_SOURCE_EXTENDED
    #include <arpa/inet.h>
  #endif
#endif

}

#include "rapidjson/writer.h"
#include "rapidjson/stringbuffer.h"
#include "C.h"

using namespace rapidjson;

const char *(HttpServer::TAG) = "HttpServer";

static void HttpServiceThread(void *arg) {
  HttpServer *httpServer = (HttpServer *)arg;
  struct event_base *base = (struct event_base *)httpServer->GetEventBase();
  if (base != NULL) {
    event_base_dispatch(base);
  }
}

static void onWakeup(evutil_socket_t fd, short, void *arg) {
  uint64_t val = 0;
  (void)read(fd, &val, sizeof(val));
  struct event_base *base = (struct event_base *)arg;
  if (base != NULL) {
    event_base_loopbreak(base);
  }
}

HttpServer::HttpServer() {
  this->listenPort = 8989;
  this->webroot = "";
  this->base = NULL;
  this->http = NULL;
  this->handle = NULL;
  this->wakeupFd = -1;
  this->wakeupEvent = NULL;
  this->httpServerThread = NULL;
}

static const struct table_entry {
  const char *extension;
  const char *content_type;
} content_type_table[] = {
    {"txt", "text/plain; charset=utf-8"},
    {"html", "text/html; charset=utf-8"},
    {"htm", "text/html; charset=utf-8"},
    {"css", "text/css; charset=utf-8"},
    {"js", "application/javascript; charset=utf-8"},
    {"json", "application/json; charset=utf-8"},
    {"gif", "image/gif"},
    {"jpg", "image/jpeg"},
    {"jpeg", "image/jpeg"},
    {"png", "image/png"},
    {"webp", "image/webp"},
    {"svg", "image/svg+xml"},
    {"m3u8", "application/vnd.apple.mpegurl"},
    {"ts", "video/MP2T"},
    {"mp4", "video/mp4"},
    {"mp3", "audio/mpeg"},
    {"pdf", "application/pdf"},
    {NULL, NULL},
};

/* Try to guess a good content-type for 'path' */
static const char *guess_content_type(const char *path) {
  const char *last_period, *extension;
  const struct table_entry *ent;
  last_period = strrchr(path, '.');
  if (!last_period || strchr(last_period, '/'))
    goto not_found; /* no extension */
  extension = last_period + 1;
  for (ent = &content_type_table[0]; ent->extension; ++ent) {
    if (!evutil_ascii_strcasecmp(ent->extension, extension))
      return ent->content_type;
  }

not_found:
  return "application/octet-stream";
}

HttpServer::~HttpServer() {
  Stop();
}

void HttpServer::SetListenPort(Mage_UI16 port) {
  this->listenPort = port;
}

Mage_UI16 HttpServer::GetListenPort() {
  return this->listenPort;
}

void HttpServer::SetWebRoot(string webroot) {
  this->webroot = webroot;
}

string HttpServer::GetWebRoot() {
  return this->webroot;
}

void HttpServer::SetExternalResolver(ExternalRequestResolver resolver) {
  this->externalResolver = std::move(resolver);
}

Mage_Result HttpServer::Start() {
#ifdef _WIN32
  WSADATA WSAData;
  WSAStartup(0x101, &WSAData);
#else
  if (signal(SIGPIPE, SIG_IGN) == SIG_ERR)
    return Mage_FAILURE;
#endif

  base = event_base_new();
  if (!base) {
    int errorid = 1;
    string how = "Couldn't create an event_base";
    string howto = "Out of memory or system resource limit reached.";
    makeErrorMessage(errorid, how, howto);
    LOGE(TAG, "Couldn't create an event_base: exiting");
    return Mage_FAILURE;
  }

  /* Create a new evhttp object to handle requests. */
  http = evhttp_new(base);
  if (!http) {
    int errorid = 2;
    string how = "Couldn't create evhttp";
    string howto = "Out of memory or system resource limit reached.";
    makeErrorMessage(errorid, how, howto);
    LOGE(TAG, "couldn't create evhttp. exiting.");
    event_base_free(base);
    base = NULL;
    return Mage_FAILURE;
  }

  /* Accept arbitrary GET requests with generic callback. */
  evhttp_set_gencb(http, onHttpRequest, (void *)this);

  /* Bind listening socket. */
  handle = evhttp_bind_socket_with_handle(http, "0.0.0.0", listenPort);
  if (!handle) {
    char str[64];
    snprintf(str, sizeof(str), "Couldn't bind to port %d.", (int)listenPort);

    int errorid = 3;
    string how = string(str);
    string howto = "Try another port (for example 8080 or 8888). Ports below 1024 require root.";
    makeErrorMessage(errorid, how, howto);
    LOGE(TAG, "Couldn't bind to port %d. Exiting.\n", (int)listenPort);
    evhttp_free(http);
    http = NULL;
    event_base_free(base);
    base = NULL;
    return Mage_FAILURE;
  }

  wakeupFd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
  if (wakeupFd >= 0) {
    wakeupEvent = event_new(base, wakeupFd, EV_READ, onWakeup, (void *)base);
    if (wakeupEvent != NULL) {
      event_add(wakeupEvent, NULL);
    }
  }

  this->httpServerThread = new std::thread(HttpServiceThread, this);

  return Mage_SUCCESS;
}

void HttpServer::Stop() {
  if (wakeupFd >= 0) {
    uint64_t one = 1;
    (void)write(wakeupFd, &one, sizeof(one));
  } else if (base != NULL) {
    event_base_loopbreak(base);
  }
  if (httpServerThread != NULL) {
    if (httpServerThread->joinable()) {
      httpServerThread->join();
    }
    delete httpServerThread;
    httpServerThread = NULL;
  }
  if (wakeupEvent != NULL) {
    event_free(wakeupEvent);
    wakeupEvent = NULL;
  }
  if (wakeupFd >= 0) {
    close(wakeupFd);
    wakeupFd = -1;
  }
  if (http != NULL) {
    evhttp_free(http);
    http = NULL;
    handle = NULL;
  }
  if (base != NULL) {
    event_base_free(base);
    base = NULL;
  }
}

static void writeFdToBuffer(struct evbuffer *evb, int &fd) {
  struct stat st;
  if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode)) {
    if (st.st_size > 0) {
      if (evbuffer_add_file(evb, fd, 0, st.st_size) == 0) {
        fd = -1; // evbuffer now owns fd and will close it when sent
        return;
      }
    } else {
      close(fd);
      fd = -1;
      return;
    }
  }
  // Fallback for non-regular descriptors (pipes/virtual SAF files) or fallback read
  char buf[16384];
  ssize_t n;
  while ((n = read(fd, buf, sizeof(buf))) > 0) {
    evbuffer_add(evb, buf, (size_t)n);
  }
  close(fd);
  fd = -1;
}

void HttpServer::onHttpRequest(struct evhttp_request *req, void *arg) {
  struct evbuffer *evb = NULL;
  HttpServer *httpServer = (HttpServer *)arg;
  string docrootStr = httpServer->GetWebRoot();
  const char *docroot = docrootStr.c_str();
  const char *uri = evhttp_request_get_uri(req);
  struct evhttp_uri *decoded = NULL;
  const char *path = NULL;
  char *decoded_path = NULL;
  char *whole_path = NULL;
  size_t len;
  int fd = -1;
  struct stat st;

  int cmd = evhttp_request_get_command(req);
  if (cmd != EVHTTP_REQ_GET && cmd != EVHTTP_REQ_HEAD) {
    evhttp_send_error(req, HTTP_BADREQUEST, 0);
    return;
  }

  LOGD(TAG, "Got a request for <%s>\n", uri);

  decoded = evhttp_uri_parse(uri);
  if (!decoded) {
    LOGE(TAG, "Invalid URI. Sending BADREQUEST\n");
    evhttp_send_error(req, HTTP_BADREQUEST, 0);
    return;
  }

  path = evhttp_uri_get_path(decoded);
  if (!path || strlen(path) == 0) {
    path = "/";
  }

  decoded_path = evhttp_uridecode(path, 0, NULL);
  if (decoded_path == NULL)
    goto err;

  if (strstr(decoded_path, ".."))
    goto err;

  evb = evbuffer_new();

  // SAF Document Tree URI mode (Android Scoped Storage compliant)
  if (httpServer->externalResolver) {
    ExternalHttpResponse extResp;
    bool handled = httpServer->externalResolver(string(path), string(decoded_path), extResp);
    if (!handled || extResp.statusCode != 200) {
      if (extResp.fd >= 0) {
        close(extResp.fd);
      }
      int code = extResp.statusCode > 0 ? extResp.statusCode : 404;
      evhttp_send_error(req, code, code == 403 ? "Forbidden" : "Document was not found");
      goto done;
    }

    evhttp_add_header(
        evhttp_request_get_output_headers(req),
        "Content-Type",
        extResp.mimeType.empty() ? "application/octet-stream" : extResp.mimeType.c_str());

    if (extResp.isDirectory) {
      if (cmd == EVHTTP_REQ_GET && !extResp.htmlBody.empty()) {
        evbuffer_add(evb, extResp.htmlBody.data(), extResp.htmlBody.size());
      }
    } else if (extResp.fd >= 0) {
      fd = extResp.fd;
      if (cmd == EVHTTP_REQ_GET) {
        writeFdToBuffer(evb, fd);
      } else {
        close(fd);
        fd = -1;
      }
    }

    evhttp_send_reply(req, 200, "OK", evb);
    goto done;
  }

  // Standard filesystem directory fallback (for app-owned directories)
  len = strlen(decoded_path) + strlen(docroot) + 2;
  if (!(whole_path = (char *)malloc(len))) {
    LOGE(TAG, "onHttpRequest, malloc failed");
    goto err;
  }
  evutil_snprintf(whole_path, len, "%s/%s", docroot, decoded_path);

  if (stat(whole_path, &st) < 0) {
    goto err;
  }

  if (S_ISDIR(st.st_mode)) {
    DIR *d;
    struct dirent *ent;
    const char *trailing_slash = "";

    if (!strlen(path) || path[strlen(path) - 1] != '/')
      trailing_slash = "/";

    if (!(d = opendir(whole_path)))
      goto err;

    auto htmlEscape = [](const string &s) -> string {
      string out;
      out.reserve(s.size() + 16);
      for (unsigned char c : s) {
        switch (c) {
          case '&': out += "&amp;"; break;
          case '<': out += "&lt;"; break;
          case '>': out += "&gt;"; break;
          case '"': out += "&quot;"; break;
          case '\'': out += "&#39;"; break;
          default: out.push_back((char)c); break;
        }
      }
      return out;
    };

    auto urlEncodeSegment = [](const string &s) -> string {
      static const char hex[] = "0123456789ABCDEF";
      string out;
      out.reserve(s.size() * 3);
      for (unsigned char c : s) {
        if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
            c == '-' || c == '_' || c == '.' || c == '~') {
          out.push_back((char)c);
        } else {
          out.push_back('%');
          out.push_back(hex[c >> 4]);
          out.push_back(hex[c & 0x0F]);
        }
      }
      return out;
    };

    string escapedTitle = htmlEscape(decoded_path);
    string escapedBase = htmlEscape(string(path) + trailing_slash);

    evbuffer_add_printf(
        evb,
        "<!DOCTYPE html>\n"
        "<html>\n <head>\n"
        "  <meta charset=\"utf-8\">\n"
        "  <meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n"
        "  <title>%s</title>\n"
        "  <base href=\"%s\">\n"
        " </head>\n"
        " <body>\n"
        "  <h1>%s</h1>\n"
        "  <ul>\n",
        escapedTitle.c_str(),
        escapedBase.c_str(),
        escapedTitle.c_str());

    if (strcmp(decoded_path, "/") != 0 && strlen(decoded_path) > 0) {
      evbuffer_add_printf(evb, "    <li><a href=\"../\">../</a></li>\n");
    }

    while ((ent = readdir(d))) {
      const char *name = ent->d_name;
      if (strcmp(name, ".") == 0 || strcmp(name, "..") == 0) {
        continue;
      }
      bool isSubDir = (ent->d_type == DT_DIR);
      if (ent->d_type == DT_UNKNOWN || ent->d_type == DT_LNK) {
        string childFull = string(whole_path) + "/" + name;
        struct stat childSt;
        if (stat(childFull.c_str(), &childSt) == 0 && S_ISDIR(childSt.st_mode)) {
          isSubDir = true;
        }
      }
      string suffix = isSubDir ? "/" : "";
      string href = urlEncodeSegment(name) + suffix;
      string label = htmlEscape(name) + suffix;
      evbuffer_add_printf(
          evb, "    <li><a href=\"%s\">%s</a></li>\n", href.c_str(), label.c_str());
    }
    evbuffer_add_printf(evb, "  </ul>\n </body>\n</html>\n");
    closedir(d);
    evhttp_add_header(
        evhttp_request_get_output_headers(req), "Content-Type", "text/html; charset=utf-8");
  } else {
    const char *type = guess_content_type(decoded_path);
    if ((fd = open(whole_path, O_RDONLY)) < 0) {
      LOGE(TAG, "onHttpRequest, open %s failed", whole_path);
      goto err;
    }
    evhttp_add_header(evhttp_request_get_output_headers(req), "Content-Type", type);
    if (cmd == EVHTTP_REQ_GET) {
      writeFdToBuffer(evb, fd);
    } else {
      close(fd);
      fd = -1;
    }
  }

  evhttp_send_reply(req, 200, "OK", evb);
  goto done;

err:
  evhttp_send_error(req, 404, "Document was not found");
  if (fd >= 0)
    close(fd);
done:
  if (decoded)
    evhttp_uri_free(decoded);
  if (decoded_path)
    free(decoded_path);
  if (whole_path)
    free(whole_path);
  if (evb)
    evbuffer_free(evb);
}

string HttpServer::ToString() {
  return std::string();
}

void *HttpServer::GetEventBase() {
  return base;
}

string HttpServer::GetErrorMessage() {
  return err;
}

void HttpServer::makeErrorMessage(int errid, string how, string howto) {
  StringBuffer s;
  Writer<StringBuffer> writer(s);
  writer.StartObject();
  writer.Key(ERRORID.c_str());
  writer.Int(errid);
  writer.Key(ERRORHOW.c_str());
  writer.String(how.c_str());
  writer.Key(ERRORHOWTO.c_str());
  writer.String(howto.c_str());
  writer.EndObject();
  err = s.GetString();
}
