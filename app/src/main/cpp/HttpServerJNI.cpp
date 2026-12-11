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

#include "HttpServerJNI.h"
#include "IHttpServer.h"

#include <cstring>
#include <memory>

namespace {

struct ThreadJniEnvGuard {
  JavaVM *jvm = nullptr;
  bool attached = false;

  ~ThreadJniEnvGuard() {
    if (attached && jvm != nullptr) {
      jvm->DetachCurrentThread();
    }
  }

  JNIEnv *get(JavaVM *vm) {
    if (vm == nullptr) {
      return nullptr;
    }
    JNIEnv *env = nullptr;
    jint res = vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (res == JNI_OK) {
      return env;
    }
    if (res == JNI_EDETACHED) {
      if (vm->AttachCurrentThread(&env, nullptr) == JNI_OK) {
        jvm = vm;
        attached = true;
        return env;
      }
    }
    return nullptr;
  }
};

JNIEnv *getThreadEnv(JavaVM *vm) {
  thread_local ThreadJniEnvGuard guard;
  return guard.get(vm);
}

struct JniCallbackContext {
  JavaVM *jvm = nullptr;
  jobject serverGlobalRef = nullptr;
  jmethodID resolveMethodId = nullptr;
  jfieldID statusCodeField = nullptr;
  jfieldID isDirectoryField = nullptr;
  jfieldID fdField = nullptr;
  jfieldID mimeTypeField = nullptr;
  jfieldID htmlBodyField = nullptr;

  ~JniCallbackContext() {
    if (serverGlobalRef != nullptr && jvm != nullptr) {
      JNIEnv *env = nullptr;
      bool detach = false;
      if (jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_EDETACHED) {
        if (jvm->AttachCurrentThread(&env, nullptr) == JNI_OK) {
          detach = true;
        }
      }
      if (env != nullptr) {
        env->DeleteGlobalRef(serverGlobalRef);
      }
      if (detach) {
        jvm->DetachCurrentThread();
      }
    }
  }
};

} // namespace

JNIEXPORT jlong JNICALL Java_com_streamingnology_httpserver_HTTPServer_nativeCreate(
    JNIEnv *, jobject) {
  IHttpServer *httpServer = IHttpServer::CreateInstance();
  return reinterpret_cast<jlong>(httpServer);
}

JNIEXPORT void JNICALL Java_com_streamingnology_httpserver_HTTPServer_nativeOpen(
    JNIEnv *env, jobject thiz, jlong httpServer, jstring webroot, jint port) {
  IHttpServer *pHttpServer = reinterpret_cast<IHttpServer *>(httpServer);
  if (pHttpServer == nullptr || webroot == nullptr) {
    return;
  }

  const char *rootChars = env->GetStringUTFChars(webroot, nullptr);
  std::string rootStr(rootChars != nullptr ? rootChars : "");
  if (rootChars != nullptr) {
    env->ReleaseStringUTFChars(webroot, rootChars);
  }

  pHttpServer->SetWebRoot(rootStr);
  pHttpServer->SetListenPort(static_cast<Mage_UI16>(port));

  if (rootStr.rfind("content://", 0) == 0) {
    auto ctx = std::make_shared<JniCallbackContext>();
    env->GetJavaVM(&ctx->jvm);
    ctx->serverGlobalRef = env->NewGlobalRef(thiz);

    jclass serverCls = env->GetObjectClass(thiz);
    ctx->resolveMethodId = env->GetMethodID(
        serverCls,
        "resolveSafRequest",
        "(Ljava/lang/String;Ljava/lang/String;)"
        "Lcom/streamingnology/httpserver/SafWebRootHelper$SafHttpResult;");
    env->DeleteLocalRef(serverCls);

    jclass resCls = env->FindClass("com/streamingnology/httpserver/SafWebRootHelper$SafHttpResult");
    if (resCls != nullptr) {
      ctx->statusCodeField = env->GetFieldID(resCls, "statusCode", "I");
      ctx->isDirectoryField = env->GetFieldID(resCls, "isDirectory", "Z");
      ctx->fdField = env->GetFieldID(resCls, "fd", "I");
      ctx->mimeTypeField = env->GetFieldID(resCls, "mimeType", "Ljava/lang/String;");
      ctx->htmlBodyField = env->GetFieldID(resCls, "htmlBody", "Ljava/lang/String;");
      env->DeleteLocalRef(resCls);
    }

    pHttpServer->SetExternalResolver(
        [ctx](
            const std::string &rawPath,
            const std::string &decodedPath,
            ExternalHttpResponse &outResp) -> bool {
          JNIEnv *tEnv = getThreadEnv(ctx->jvm);
          if (tEnv == nullptr || ctx->resolveMethodId == nullptr) {
            return false;
          }

          jstring jRaw = tEnv->NewStringUTF(rawPath.c_str());
          jstring jDecoded = tEnv->NewStringUTF(decodedPath.c_str());
          jobject jResult = tEnv->CallObjectMethod(
              ctx->serverGlobalRef, ctx->resolveMethodId, jRaw, jDecoded);
          tEnv->DeleteLocalRef(jRaw);
          tEnv->DeleteLocalRef(jDecoded);

          if (tEnv->ExceptionCheck()) {
            tEnv->ExceptionClear();
            return false;
          }
          if (jResult == nullptr) {
            return false;
          }

          outResp.statusCode = tEnv->GetIntField(jResult, ctx->statusCodeField);
          outResp.isDirectory = tEnv->GetBooleanField(jResult, ctx->isDirectoryField) == JNI_TRUE;
          outResp.fd = tEnv->GetIntField(jResult, ctx->fdField);

          auto jMime = static_cast<jstring>(tEnv->GetObjectField(jResult, ctx->mimeTypeField));
          if (jMime != nullptr) {
            const char *mimeChars = tEnv->GetStringUTFChars(jMime, nullptr);
            if (mimeChars != nullptr) {
              outResp.mimeType.assign(mimeChars);
              tEnv->ReleaseStringUTFChars(jMime, mimeChars);
            }
            tEnv->DeleteLocalRef(jMime);
          }

          if (outResp.isDirectory) {
            auto jHtml = static_cast<jstring>(tEnv->GetObjectField(jResult, ctx->htmlBodyField));
            if (jHtml != nullptr) {
              const char *htmlChars = tEnv->GetStringUTFChars(jHtml, nullptr);
              if (htmlChars != nullptr) {
                outResp.htmlBody.assign(htmlChars);
                tEnv->ReleaseStringUTFChars(jHtml, htmlChars);
              }
              tEnv->DeleteLocalRef(jHtml);
            }
          }

          tEnv->DeleteLocalRef(jResult);
          return true;
        });
  } else {
    pHttpServer->SetExternalResolver(nullptr);
  }
}

JNIEXPORT jint JNICALL Java_com_streamingnology_httpserver_HTTPServer_nativeStart(
    JNIEnv *, jobject, jlong httpServer) {
  IHttpServer *pHttpServer = reinterpret_cast<IHttpServer *>(httpServer);
  if (pHttpServer != nullptr) {
    return pHttpServer->Start();
  }
  return 0;
}

JNIEXPORT void JNICALL Java_com_streamingnology_httpserver_HTTPServer_nativeStop(
    JNIEnv *, jobject, jlong httpServer) {
  IHttpServer *pHttpServer = reinterpret_cast<IHttpServer *>(httpServer);
  if (pHttpServer != nullptr) {
    pHttpServer->Stop();
    pHttpServer->SetExternalResolver(nullptr);
    delete pHttpServer;
  }
}

JNIEXPORT jstring JNICALL Java_com_streamingnology_httpserver_HTTPServer_nativeGetErrorMessage(
    JNIEnv *env, jobject, jlong httpServer) {
  IHttpServer *pHttpServer = reinterpret_cast<IHttpServer *>(httpServer);
  if (pHttpServer != nullptr) {
    string message = pHttpServer->GetErrorMessage();
    return env->NewStringUTF(message.c_str());
  }
  return env->NewStringUTF("");
}
