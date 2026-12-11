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
  #include <sys/statvfs.h>
  #include <sys/socket.h>
  #include <signal.h>
  #include <fcntl.h>
  #include <unistd.h>
  #include <dirent.h>
  #include <stdint.h>
  #include <errno.h>
  #include <sys/queue.h>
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

#include <algorithm>
#include <vector>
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

HttpServer::HttpServer() : uploadEnabled(false) {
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

void HttpServer::SetUploadEnabled(bool enabled) {
  this->uploadEnabled.store(enabled);
}

bool HttpServer::IsUploadEnabled() {
  return this->uploadEnabled.load();
}

void HttpServer::SetExternalResolver(ExternalRequestResolver resolver) {
  this->externalResolver = std::move(resolver);
}

void HttpServer::SetExternalUploadHandler(ExternalUploadHandler handler) {
  this->externalUploadHandler = std::move(handler);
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

  /* Allow GET/HEAD for file browsing and POST for chunked file uploads. */
  evhttp_set_allowed_methods(http, EVHTTP_REQ_GET | EVHTTP_REQ_HEAD | EVHTTP_REQ_POST);
  /* Limit single request body size (16 MB) to avoid OOM on mobile devices. */
  evhttp_set_max_body_size(http, 16 * 1024 * 1024);

  /* Accept requests with generic callback. */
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

static void sendJsonReply(
    struct evhttp_request *req, int code, const char *reason, const string &jsonBody) {
  struct evbuffer *evb = evbuffer_new();
  if (evb != NULL) {
    evbuffer_add(evb, jsonBody.data(), jsonBody.size());
  }
  evhttp_add_header(
      evhttp_request_get_output_headers(req), "Content-Type", "application/json; charset=utf-8");
  evhttp_add_header(evhttp_request_get_output_headers(req), "Cache-Control", "no-store");
  evhttp_send_reply(req, code, reason, evb);
  if (evb != NULL) {
    evbuffer_free(evb);
  }
}

static string makeJsonError(const string &msg) {
  StringBuffer s;
  Writer<StringBuffer> writer(s);
  writer.StartObject();
  writer.Key("ok");
  writer.Bool(false);
  writer.Key("error");
  writer.String(msg.c_str());
  writer.EndObject();
  return s.GetString();
}

static bool isValidUploadId(const string &id) {
  if (id.empty() || id.size() > 64) {
    return false;
  }
  for (unsigned char c : id) {
    bool ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
              (c >= '0' && c <= '9') || c == '-' || c == '_';
    if (!ok) {
      return false;
    }
  }
  return true;
}

static bool isSafeDirPath(const string &dir) {
  if (dir.find('\\') != string::npos || dir.find('\0') != string::npos) {
    return false;
  }
  size_t i = 0;
  while (i < dir.size()) {
    size_t slash = dir.find('/', i);
    string seg = (slash == string::npos) ? dir.substr(i) : dir.substr(i, slash - i);
    if (seg == "..") {
      return false;
    }
    if (slash == string::npos) {
      break;
    }
    i = slash + 1;
  }
  return true;
}

static bool isSafeFileName(const string &name) {
  if (name.empty() || name.size() > 255 || name == "." || name == "..") {
    return false;
  }
  for (unsigned char c : name) {
    if (c < 0x20 || c == '/' || c == '\\') {
      return false;
    }
  }
  return true;
}

static string resolveUniqueFileName(const string &targetDir, const string &originalName) {
  struct stat st;
  string candidate = originalName;
  string full = targetDir + "/" + candidate;
  if (stat(full.c_str(), &st) != 0) {
    return candidate;
  }

  size_t dotPos = originalName.rfind('.');
  string stem = originalName;
  string ext;
  if (dotPos != string::npos && dotPos > 0) {
    stem = originalName.substr(0, dotPos);
    ext = originalName.substr(dotPos);
  }

  for (int i = 1; i <= 9999; ++i) {
    candidate = stem + " (" + std::to_string(i) + ")" + ext;
    full = targetDir + "/" + candidate;
    if (stat(full.c_str(), &st) != 0) {
      return candidate;
    }
  }
  return candidate;
}

static bool writeAllToFd(int fd, const char *data, size_t len) {
  size_t written = 0;
  while (written < len) {
    ssize_t n = write(fd, data + written, len - written);
    if (n < 0) {
      if (errno == EINTR) {
        continue;
      }
      return false;
    }
    written += (size_t)n;
  }
  return true;
}

void HttpServer::handleUploadRequest(struct evhttp_request *req, struct evhttp_uri *decoded) {
  if (!uploadEnabled.load()) {
    sendJsonReply(req, 403, "Forbidden", makeJsonError("File upload is disabled in app settings."));
    return;
  }

  const char *query = evhttp_uri_get_query(decoded);
  if (query == NULL || strlen(query) == 0) {
    sendJsonReply(req, 400, "Bad Request", makeJsonError("Missing upload query parameters."));
    return;
  }

  struct evkeyvalq params;
  TAILQ_INIT(&params);
  if (evhttp_parse_query_str(query, &params) != 0) {
    sendJsonReply(req, 400, "Bad Request", makeJsonError("Invalid upload query string."));
    return;
  }

  const char *dirVal = evhttp_find_header(&params, "dir");
  const char *nameVal = evhttp_find_header(&params, "name");
  const char *uploadIdVal = evhttp_find_header(&params, "uploadId");
  const char *offsetVal = evhttp_find_header(&params, "offset");
  const char *totalVal = evhttp_find_header(&params, "total");
  const char *doneVal = evhttp_find_header(&params, "done");
  const char *cancelVal = evhttp_find_header(&params, "cancel");

  string dir = (dirVal != NULL && strlen(dirVal) > 0) ? string(dirVal) : "/";
  string name = nameVal != NULL ? string(nameVal) : "";
  string uploadId = uploadIdVal != NULL ? string(uploadIdVal) : "";
  int64_t offset = offsetVal != NULL ? strtoll(offsetVal, NULL, 10) : 0;
  int64_t total = totalVal != NULL ? strtoll(totalVal, NULL, 10) : 0;
  bool isDone = (doneVal != NULL && strcmp(doneVal, "1") == 0);
  bool isCancel = (cancelVal != NULL && strcmp(cancelVal, "1") == 0);

  evhttp_clear_headers(&params);

  if (!isValidUploadId(uploadId)) {
    sendJsonReply(req, 400, "Bad Request", makeJsonError("Invalid uploadId."));
    return;
  }
  if (!isSafeDirPath(dir)) {
    sendJsonReply(req, 403, "Forbidden", makeJsonError("Invalid target directory."));
    return;
  }
  if (!isCancel && !isSafeFileName(name)) {
    sendJsonReply(req, 400, "Bad Request", makeJsonError("Invalid file name."));
    return;
  }
  if (offset < 0 || total < 0) {
    sendJsonReply(req, 400, "Bad Request", makeJsonError("Invalid offset or total size."));
    return;
  }

  // Delegate to SAF upload handler when running in content:// mode
  if (externalUploadHandler) {
    struct evbuffer *inBuf = evhttp_request_get_input_buffer(req);
    size_t bodyLen = inBuf != NULL ? evbuffer_get_length(inBuf) : 0;
    std::vector<char> body(bodyLen);
    if (bodyLen > 0) {
      evbuffer_remove(inBuf, body.data(), bodyLen);
    }

    ExternalUploadResponse extResp;
    bool handled = externalUploadHandler(
        dir, name, uploadId, offset, total, isDone, isCancel, body.data(), body.size(), extResp);
    if (!handled) {
      sendJsonReply(req, 500, "Internal Server Error", makeJsonError("SAF upload failed."));
      return;
    }
    int code = extResp.statusCode > 0 ? extResp.statusCode : 200;
    const char *reason = (code == 200) ? "OK" : (code == 403 ? "Forbidden" : "Error");
    string respJson = extResp.jsonBody.empty()
        ? (code == 200 ? "{\"ok\":true}" : makeJsonError("Upload failed."))
        : extResp.jsonBody;
    sendJsonReply(req, code, reason, respJson);
    return;
  }

  // POSIX filesystem upload handling
  string targetDir = webroot;
  while (targetDir.size() > 1 && targetDir.back() == '/') {
    targetDir.pop_back();
  }
  string cleanSub = dir;
  while (!cleanSub.empty() && cleanSub.front() == '/') {
    cleanSub.erase(cleanSub.begin());
  }
  while (!cleanSub.empty() && cleanSub.back() == '/') {
    cleanSub.pop_back();
  }
  if (!cleanSub.empty()) {
    targetDir += "/" + cleanSub;
  }

  struct stat dirSt;
  if (stat(targetDir.c_str(), &dirSt) != 0 || !S_ISDIR(dirSt.st_mode)) {
    sendJsonReply(req, 404, "Not Found", makeJsonError("Target directory does not exist."));
    return;
  }

  string tempPath = targetDir + "/.upload_" + uploadId + ".part";
  if (isCancel) {
    unlink(tempPath.c_str());
    sendJsonReply(req, 200, "OK", "{\"ok\":true,\"cancelled\":true}");
    return;
  }

  if (offset == 0 && total > 0) {
    struct statvfs vfs;
    if (statvfs(targetDir.c_str(), &vfs) == 0) {
      uint64_t availBytes = (uint64_t)vfs.f_bavail * (uint64_t)vfs.f_frsize;
      if (availBytes < (uint64_t)total) {
        sendJsonReply(
            req, 507, "Insufficient Storage", makeJsonError("Insufficient storage space on device."));
        return;
      }
    }
  }

  int fd = -1;
  if (offset == 0) {
    fd = open(tempPath.c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0644);
  } else {
    struct stat partSt;
    if (stat(tempPath.c_str(), &partSt) != 0) {
      sendJsonReply(req, 409, "Conflict", makeJsonError("Upload session not found."));
      return;
    }
    if ((int64_t)partSt.st_size != offset) {
      sendJsonReply(req, 409, "Conflict", makeJsonError("Upload offset mismatch."));
      return;
    }
    fd = open(tempPath.c_str(), O_WRONLY);
    if (fd >= 0 && lseek(fd, (off_t)offset, SEEK_SET) < 0) {
      close(fd);
      fd = -1;
    }
  }

  if (fd < 0) {
    LOGE(TAG, "Failed to open upload temp file %s: %s", tempPath.c_str(), strerror(errno));
    sendJsonReply(
        req, 500, "Internal Server Error", makeJsonError("Unable to write to target directory."));
    return;
  }

  struct evbuffer *inBuf = evhttp_request_get_input_buffer(req);
  size_t chunkWritten = 0;
  char ioBuf[65536];
  bool writeOk = true;
  if (inBuf != NULL) {
    while (evbuffer_get_length(inBuf) > 0) {
      int n = evbuffer_remove(inBuf, ioBuf, sizeof(ioBuf));
      if (n <= 0) {
        break;
      }
      if (!writeAllToFd(fd, ioBuf, (size_t)n)) {
        writeOk = false;
        break;
      }
      chunkWritten += (size_t)n;
    }
  }
  close(fd);

  if (!writeOk) {
    unlink(tempPath.c_str());
    sendJsonReply(
        req, 500, "Internal Server Error", makeJsonError("Failed to write uploaded data to storage."));
    return;
  }

  int64_t newOffset = offset + (int64_t)chunkWritten;

  if (isDone) {
    string finalName = resolveUniqueFileName(targetDir, name);
    string finalPath = targetDir + "/" + finalName;
    if (rename(tempPath.c_str(), finalPath.c_str()) != 0) {
      LOGE(TAG, "Failed to rename %s -> %s: %s", tempPath.c_str(), finalPath.c_str(), strerror(errno));
      unlink(tempPath.c_str());
      sendJsonReply(
          req, 500, "Internal Server Error", makeJsonError("Failed to finalize uploaded file."));
      return;
    }

    StringBuffer s;
    Writer<StringBuffer> writer(s);
    writer.StartObject();
    writer.Key("ok");
    writer.Bool(true);
    writer.Key("done");
    writer.Bool(true);
    writer.Key("savedName");
    writer.String(finalName.c_str());
    writer.Key("bytesWritten");
    writer.Int64(newOffset);
    writer.EndObject();
    sendJsonReply(req, 200, "OK", s.GetString());
    return;
  }

  StringBuffer s;
  Writer<StringBuffer> writer(s);
  writer.StartObject();
  writer.Key("ok");
  writer.Bool(true);
  writer.Key("done");
  writer.Bool(false);
  writer.Key("offset");
  writer.Int64(newOffset);
  writer.EndObject();
  sendJsonReply(req, 200, "OK", s.GetString());
}

static void appendDirectoryStylesAndHeader(
    struct evbuffer *evb,
    const string &escapedTitle,
    const string &escapedBase,
    bool uploadEnabled,
    const string &escapedCurrentDir) {
  evbuffer_add_printf(
      evb,
      "<!DOCTYPE html>\n"
      "<html lang=\"en\">\n"
      "<head>\n"
      "  <meta charset=\"utf-8\">\n"
      "  <meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n"
      "  <title>%s</title>\n"
      "  <base href=\"%s\">\n"
      "  <style>\n"
      "    :root { color-scheme: light dark; --bg: #f8fafc; --card: #ffffff; --border: #e2e8f0; "
      "--text: #0f172a; --muted: #64748b; --accent: #2563eb; --accent-bg: #eff6ff; "
      "--danger: #dc2626; --ok: #16a34a; }\n"
      "    @media (prefers-color-scheme: dark) {\n"
      "      :root { --bg: #0f172a; --card: #1e293b; --border: #334155; --text: #f1f5f9; "
      "--muted: #94a3b8; --accent: #60a5fa; --accent-bg: #172554; --danger: #f87171; "
      "--ok: #4ade80; }\n"
      "    }\n"
      "    * { box-sizing: border-box; }\n"
      "    body { margin: 0; font-family: system-ui, -apple-system, Segoe UI, Roboto, sans-serif; "
      "background: var(--bg); color: var(--text); padding: 20px 16px 40px; }\n"
      "    .wrap { max-width: 820px; margin: 0 auto; }\n"
      "    h1 { font-size: 1.25rem; margin: 0 0 16px; word-break: break-all; }\n"
      "    .card { background: var(--card); border: 1px solid var(--border); border-radius: 14px; "
      "overflow: hidden; margin-bottom: 16px; }\n"
      "    .upload-box { padding: 18px; }\n"
      "    .dropzone { border: 2px dashed var(--border); border-radius: 12px; padding: 22px 16px; "
      "text-align: center; transition: border-color .15s, background .15s; cursor: pointer; }\n"
      "    .dropzone.dragover { border-color: var(--accent); background: var(--accent-bg); }\n"
      "    .dropzone p { margin: 0 0 10px; color: var(--muted); font-size: 0.92rem; }\n"
      "    .btn { display: inline-block; background: var(--accent); color: #fff; border: none; "
      "border-radius: 8px; padding: 8px 16px; font-size: 0.9rem; font-weight: 600; cursor: pointer; }\n"
      "    .btn-sm { background: transparent; color: var(--danger); border: 1px solid var(--border); "
      "border-radius: 6px; padding: 3px 9px; font-size: 0.8rem; cursor: pointer; }\n"
      "    .queue { margin-top: 12px; display: flex; flex-direction: column; gap: 8px; }\n"
      "    .q-item { border: 1px solid var(--border); border-radius: 10px; padding: 10px 12px; "
      "font-size: 0.88rem; }\n"
      "    .q-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; "
      "margin-bottom: 6px; }\n"
      "    .q-name { font-weight: 600; word-break: break-all; }\n"
      "    .q-meta { color: var(--muted); font-size: 0.8rem; white-space: nowrap; }\n"
      "    progress { width: 100%%; height: 8px; accent-color: var(--accent); }\n"
      "    .q-status { margin-top: 4px; font-size: 0.8rem; color: var(--muted); }\n"
      "    .q-status.ok { color: var(--ok); }\n"
      "    .q-status.err { color: var(--danger); }\n"
      "    ul.files { list-style: none; margin: 0; padding: 0; }\n"
      "    ul.files li { border-bottom: 1px solid var(--border); }\n"
      "    ul.files li:last-child { border-bottom: none; }\n"
      "    ul.files a { display: block; padding: 12px 16px; color: var(--text); text-decoration: none; "
      "word-break: break-all; }\n"
      "    ul.files a:hover { background: var(--accent-bg); color: var(--accent); }\n"
      "    .empty { padding: 20px 16px; color: var(--muted); text-align: center; font-size: 0.92rem; }\n"
      "  </style>\n"
      "</head>\n"
      "<body>\n"
      "<div class=\"wrap\">\n"
      "  <h1>%s</h1>\n",
      escapedTitle.c_str(),
      escapedBase.c_str(),
      escapedTitle.c_str());

  if (uploadEnabled) {
    evbuffer_add_printf(
        evb,
        "  <div class=\"card upload-box\" id=\"upload-card\" data-dir=\"%s\">\n"
        "    <div class=\"dropzone\" id=\"dropzone\">\n"
        "      <p>Drag &amp; drop files here to upload to this folder</p>\n"
        "      <button type=\"button\" class=\"btn\" id=\"pick-btn\">Choose Files</button>\n"
        "      <input type=\"file\" id=\"file-input\" multiple hidden>\n"
        "    </div>\n"
        "    <div class=\"queue\" id=\"upload-queue\"></div>\n"
        "  </div>\n",
        escapedCurrentDir.c_str());
  }

  evbuffer_add_printf(evb, "  <div class=\"card\">\n    <ul class=\"files\">\n");
}

static void appendDirectoryFooterAndScript(struct evbuffer *evb, bool uploadEnabled) {
  evbuffer_add_printf(evb, "    </ul>\n  </div>\n</div>\n");
  if (uploadEnabled) {
    evbuffer_add_printf(
        evb,
        "<script>\n"
        "(function() {\n"
        "  const CHUNK_SIZE = 2 * 1024 * 1024;\n"
        "  const card = document.getElementById('upload-card');\n"
        "  const dropzone = document.getElementById('dropzone');\n"
        "  const pickBtn = document.getElementById('pick-btn');\n"
        "  const fileInput = document.getElementById('file-input');\n"
        "  const queueEl = document.getElementById('upload-queue');\n"
        "  const targetDir = card.dataset.dir || '/';\n"
        "  let activeCount = 0;\n"
        "  let completedSuccess = 0;\n"
        "\n"
        "  function fmtSize(b) {\n"
        "    if (b < 1024) return b + ' B';\n"
        "    if (b < 1048576) return (b / 1024).toFixed(1) + ' KB';\n"
        "    if (b < 1073741824) return (b / 1048576).toFixed(1) + ' MB';\n"
        "    return (b / 1073741824).toFixed(2) + ' GB';\n"
        "  }\n"
        "\n"
        "  function makeId() {\n"
        "    return Date.now().toString(36) + '_' + Math.random().toString(36).slice(2, 10);\n"
        "  }\n"
        "\n"
        "  async function uploadFile(file) {\n"
        "    const uploadId = makeId();\n"
        "    const controller = new AbortController();\n"
        "    let cancelled = false;\n"
        "    activeCount++;\n"
        "\n"
        "    const item = document.createElement('div');\n"
        "    item.className = 'q-item';\n"
        "    const top = document.createElement('div');\n"
        "    top.className = 'q-top';\n"
        "    const nameEl = document.createElement('span');\n"
        "    nameEl.className = 'q-name';\n"
        "    nameEl.textContent = file.name;\n"
        "    const metaEl = document.createElement('span');\n"
        "    metaEl.className = 'q-meta';\n"
        "    metaEl.textContent = fmtSize(file.size);\n"
        "    const cancelBtn = document.createElement('button');\n"
        "    cancelBtn.type = 'button';\n"
        "    cancelBtn.className = 'btn-sm';\n"
        "    cancelBtn.textContent = 'Cancel';\n"
        "    top.append(nameEl, metaEl, cancelBtn);\n"
        "    const prog = document.createElement('progress');\n"
        "    prog.max = Math.max(file.size, 1);\n"
        "    prog.value = 0;\n"
        "    const statusEl = document.createElement('div');\n"
        "    statusEl.className = 'q-status';\n"
        "    statusEl.textContent = 'Uploading... 0%%';\n"
        "    item.append(top, prog, statusEl);\n"
        "    queueEl.prepend(item);\n"
        "\n"
        "    cancelBtn.addEventListener('click', () => {\n"
        "      cancelled = true;\n"
        "      controller.abort();\n"
        "      cancelBtn.disabled = true;\n"
        "    });\n"
        "\n"
        "    try {\n"
        "      let offset = 0;\n"
        "      const total = file.size;\n"
        "      do {\n"
        "        const end = Math.min(offset + CHUNK_SIZE, total);\n"
        "        const chunk = file.slice(offset, end);\n"
        "        const isLast = end >= total;\n"
        "        const qs = new URLSearchParams({\n"
        "          dir: targetDir,\n"
        "          name: file.name,\n"
        "          uploadId: uploadId,\n"
        "          offset: String(offset),\n"
        "          total: String(total),\n"
        "          done: isLast ? '1' : '0'\n"
        "        });\n"
        "        const res = await fetch('/__api/upload?' + qs.toString(), {\n"
        "          method: 'POST',\n"
        "          body: chunk,\n"
        "          signal: controller.signal\n"
        "        });\n"
        "        const data = await res.json().catch(() => ({}));\n"
        "        if (!res.ok || !data.ok) {\n"
        "          throw new Error(data.error || ('HTTP ' + res.status));\n"
        "        }\n"
        "        offset = end;\n"
        "        prog.value = total === 0 ? 1 : offset;\n"
        "        const pct = total === 0 ? 100 : Math.round((offset / total) * 100);\n"
        "        statusEl.textContent = isLast\n"
        "          ? ('Uploaded as ' + (data.savedName || file.name))\n"
        "          : ('Uploading... ' + pct + '%%');\n"
        "        if (isLast) {\n"
        "          statusEl.classList.add('ok');\n"
        "          cancelBtn.remove();\n"
        "          completedSuccess++;\n"
        "        }\n"
        "      } while (offset < total);\n"
        "    } catch (err) {\n"
        "      cancelBtn.remove();\n"
        "      if (cancelled) {\n"
        "        statusEl.textContent = 'Cancelled';\n"
        "        const qs = new URLSearchParams({ dir: targetDir, uploadId: uploadId, cancel: '1' });\n"
        "        fetch('/__api/upload?' + qs.toString(), { method: 'POST' }).catch(() => {});\n"
        "      } else {\n"
        "        statusEl.classList.add('err');\n"
        "        statusEl.textContent = 'Failed: ' + (err && err.message ? err.message : 'Network error');\n"
        "      }\n"
        "    } finally {\n"
        "      activeCount--;\n"
        "      if (activeCount === 0 && completedSuccess > 0) {\n"
        "        setTimeout(() => location.reload(), 600);\n"
        "      }\n"
        "    }\n"
        "  }\n"
        "\n"
        "  function handleFiles(fileList) {\n"
        "    const files = Array.from(fileList || []);\n"
        "    (async () => {\n"
        "      for (const f of files) {\n"
        "        await uploadFile(f);\n"
        "      }\n"
        "    })();\n"
        "  }\n"
        "\n"
        "  pickBtn.addEventListener('click', (e) => { e.stopPropagation(); fileInput.click(); });\n"
        "  dropzone.addEventListener('click', () => fileInput.click());\n"
        "  fileInput.addEventListener('change', () => { handleFiles(fileInput.files); fileInput.value = ''; });\n"
        "  dropzone.addEventListener('dragover', (e) => { e.preventDefault(); dropzone.classList.add('dragover'); });\n"
        "  dropzone.addEventListener('dragleave', () => dropzone.classList.remove('dragover'));\n"
        "  dropzone.addEventListener('drop', (e) => {\n"
        "    e.preventDefault();\n"
        "    dropzone.classList.remove('dragover');\n"
        "    if (e.dataTransfer && e.dataTransfer.files) handleFiles(e.dataTransfer.files);\n"
        "  });\n"
        "})();\n"
        "</script>\n");
  }
  evbuffer_add_printf(evb, "</body>\n</html>\n");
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
  if (cmd != EVHTTP_REQ_GET && cmd != EVHTTP_REQ_HEAD && cmd != EVHTTP_REQ_POST) {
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

  if (cmd == EVHTTP_REQ_POST) {
    if (strcmp(path, "/__api/upload") == 0) {
      httpServer->handleUploadRequest(req, decoded);
    } else {
      evhttp_send_error(req, HTTP_BADMETHOD, "Method Not Allowed");
    }
    evhttp_uri_free(decoded);
    return;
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
    bool handled = httpServer->externalResolver(
        string(path), string(decoded_path), httpServer->IsUploadEnabled(), extResp);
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

    struct DirItem {
      string name;
      bool isDir;
    };
    std::vector<DirItem> items;
    while ((ent = readdir(d))) {
      const char *name = ent->d_name;
      if (strcmp(name, ".") == 0 || strcmp(name, "..") == 0) {
        continue;
      }
      // Hide in-progress chunked upload temp files
      if (strncmp(name, ".upload_", 8) == 0) {
        size_t nlen = strlen(name);
        if (nlen > 5 && strcmp(name + nlen - 5, ".part") == 0) {
          continue;
        }
      }
      bool isSubDir = (ent->d_type == DT_DIR);
      if (ent->d_type == DT_UNKNOWN || ent->d_type == DT_LNK) {
        string childFull = string(whole_path) + "/" + name;
        struct stat childSt;
        if (stat(childFull.c_str(), &childSt) == 0 && S_ISDIR(childSt.st_mode)) {
          isSubDir = true;
        }
      }
      items.push_back({string(name), isSubDir});
    }
    closedir(d);

    std::sort(items.begin(), items.end(), [](const DirItem &a, const DirItem &b) {
      if (a.isDir != b.isDir) {
        return a.isDir;
      }
      return evutil_ascii_strcasecmp(a.name.c_str(), b.name.c_str()) < 0;
    });

    bool allowUpload = httpServer->IsUploadEnabled();
    string escapedTitle = htmlEscape(decoded_path);
    string escapedBase = htmlEscape(string(path) + trailing_slash);

    appendDirectoryStylesAndHeader(evb, escapedTitle, escapedBase, allowUpload, escapedTitle);

    if (strcmp(decoded_path, "/") != 0 && strlen(decoded_path) > 0) {
      evbuffer_add_printf(evb, "      <li><a href=\"../\">../</a></li>\n");
    }

    if (items.empty()) {
      evbuffer_add_printf(evb, "      <li class=\"empty\">This folder is empty.</li>\n");
    } else {
      for (const auto &item : items) {
        string suffix = item.isDir ? "/" : "";
        string href = urlEncodeSegment(item.name) + suffix;
        string label = htmlEscape(item.name) + suffix;
        evbuffer_add_printf(
            evb, "      <li><a href=\"%s\">%s</a></li>\n", href.c_str(), label.c_str());
      }
    }

    appendDirectoryFooterAndScript(evb, allowUpload);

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
