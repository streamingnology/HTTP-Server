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
  jmethodID uploadMethodId = nullptr;
  jfieldID statusCodeField = nullptr;
  jfieldID isDirectoryField = nullptr;
  jfieldID fdField = nullptr;
  jfieldID mimeTypeField = nullptr;
  jfieldID htmlBodyField = nullptr;
  jfieldID uploadStatusCodeField = nullptr;
  jfieldID uploadJsonBodyField = nullptr;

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
    JNIEnv *env, jobject thiz, jlong httpServer, jstring webroot, jint port, jboolean uploadEnabled) {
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
  pHttpServer->SetUploadEnabled(uploadEnabled == JNI_TRUE);

  if (rootStr.rfind("content://", 0) == 0) {
    auto ctx = std::make_shared<JniCallbackContext>();
    env->GetJavaVM(&ctx->jvm);
    ctx->serverGlobalRef = env->NewGlobalRef(thiz);

    jclass serverCls = env->GetObjectClass(thiz);
    ctx->resolveMethodId = env->GetMethodID(
        serverCls,
        "resolveSafRequest",
        "(Ljava/lang/String;Ljava/lang/String;Z)"
        "Lcom/streamingnology/httpserver/SafWebRootHelper$SafHttpResult;");
    ctx->uploadMethodId = env->GetMethodID(
        serverCls,
        "handleSafUploadChunk",
        "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;JJZZ[B)"
        "Lcom/streamingnology/httpserver/SafWebRootHelper$SafUploadResult;");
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

    jclass upCls = env->FindClass("com/streamingnology/httpserver/SafWebRootHelper$SafUploadResult");
    if (upCls != nullptr) {
      ctx->uploadStatusCodeField = env->GetFieldID(upCls, "statusCode", "I");
      ctx->uploadJsonBodyField = env->GetFieldID(upCls, "jsonBody", "Ljava/lang/String;");
      env->DeleteLocalRef(upCls);
    }

    pHttpServer->SetExternalResolver(
        [ctx](
            const std::string &rawPath,
            const std::string &decodedPath,
            bool allowUpload,
            ExternalHttpResponse &outResp) -> bool {
          JNIEnv *tEnv = getThreadEnv(ctx->jvm);
          if (tEnv == nullptr || ctx->resolveMethodId == nullptr) {
            return false;
          }

          jstring jRaw = tEnv->NewStringUTF(rawPath.c_str());
          jstring jDecoded = tEnv->NewStringUTF(decodedPath.c_str());
          jobject jResult = tEnv->CallObjectMethod(
              ctx->serverGlobalRef,
              ctx->resolveMethodId,
              jRaw,
              jDecoded,
              allowUpload ? JNI_TRUE : JNI_FALSE);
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

    pHttpServer->SetExternalUploadHandler(
        [ctx](
            const std::string &dirPath,
            const std::string &fileName,
            const std::string &uploadId,
            int64_t offset,
            int64_t totalSize,
            bool isLast,
            bool isCancel,
            const char *data,
            size_t dataLen,
            ExternalUploadResponse &outResp) -> bool {
          JNIEnv *tEnv = getThreadEnv(ctx->jvm);
          if (tEnv == nullptr || ctx->uploadMethodId == nullptr) {
            return false;
          }

          jstring jDir = tEnv->NewStringUTF(dirPath.c_str());
          jstring jName = tEnv->NewStringUTF(fileName.c_str());
          jstring jUploadId = tEnv->NewStringUTF(uploadId.c_str());
          jbyteArray jData = tEnv->NewByteArray(static_cast<jsize>(dataLen));
          if (jData != nullptr && dataLen > 0 && data != nullptr) {
            tEnv->SetByteArrayRegion(
                jData, 0, static_cast<jsize>(dataLen), reinterpret_cast<const jbyte *>(data));
          }

          jobject jResult = tEnv->CallObjectMethod(
              ctx->serverGlobalRef,
              ctx->uploadMethodId,
              jDir,
              jName,
              jUploadId,
              static_cast<jlong>(offset),
              static_cast<jlong>(totalSize),
              isLast ? JNI_TRUE : JNI_FALSE,
              isCancel ? JNI_TRUE : JNI_FALSE,
              jData);

          tEnv->DeleteLocalRef(jDir);
          tEnv->DeleteLocalRef(jName);
          tEnv->DeleteLocalRef(jUploadId);
          if (jData != nullptr) {
            tEnv->DeleteLocalRef(jData);
          }

          if (tEnv->ExceptionCheck()) {
            tEnv->ExceptionClear();
            return false;
          }
          if (jResult == nullptr) {
            return false;
          }

          outResp.statusCode = tEnv->GetIntField(jResult, ctx->uploadStatusCodeField);
          auto jJson =
              static_cast<jstring>(tEnv->GetObjectField(jResult, ctx->uploadJsonBodyField));
          if (jJson != nullptr) {
            const char *jsonChars = tEnv->GetStringUTFChars(jJson, nullptr);
            if (jsonChars != nullptr) {
              outResp.jsonBody.assign(jsonChars);
              tEnv->ReleaseStringUTFChars(jJson, jsonChars);
            }
            tEnv->DeleteLocalRef(jJson);
          }

          tEnv->DeleteLocalRef(jResult);
          return true;
        });
  } else {
    pHttpServer->SetExternalResolver(nullptr);
    pHttpServer->SetExternalUploadHandler(nullptr);
  }
}

JNIEXPORT void JNICALL Java_com_streamingnology_httpserver_HTTPServer_nativeSetUploadEnabled(
    JNIEnv *, jobject, jlong httpServer, jboolean enabled) {
  IHttpServer *pHttpServer = reinterpret_cast<IHttpServer *>(httpServer);
  if (pHttpServer != nullptr) {
    pHttpServer->SetUploadEnabled(enabled == JNI_TRUE);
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
    pHttpServer->SetExternalUploadHandler(nullptr);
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
