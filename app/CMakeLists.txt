# For more information about using CMake with Android Studio, read the
# documentation: https://d.android.com/studio/projects/add-native-code.html

# Sets the minimum version of CMake required to build the native library.

cmake_minimum_required(VERSION 3.22.1)

project(httpserver_jni)

set(NOCOMPANY_SOURCE_DIR ${CMAKE_SOURCE_DIR}/../)
set(STATIC_LIBS_DIR ${NOCOMPANY_SOURCE_DIR}/app/libs)

add_library( # Sets the name of the library.
             httpserver-jni

             # Sets the library as a shared library.
             SHARED

             # Provides a relative path to your source file(s).
             src/main/cpp/HttpServer.cpp
             src/main/cpp/Log.cpp
             src/main/cpp/MageResults.cpp
             src/main/cpp/IHttpServer.cpp
             src/main/cpp/HttpServerJNI.cpp
             )

target_link_options(httpserver-jni PRIVATE "-Wl,-z,max-page-size=16384")

include_directories(
                    include/${ANDROID_ABI}
                    ../third-party/rapidjson/include
                   )

find_library( # Sets the name of the path variable.
              log-lib

              # Specifies the name of the NDK library that
              # you want CMake to locate.
              log )

add_library(event SHARED IMPORTED GLOBAL)
set_property(TARGET event PROPERTY IMPORTED_LOCATION ${STATIC_LIBS_DIR}/${ANDROID_ABI}/libevent.so)

target_link_libraries( # Specifies the target library.
                       httpserver-jni
                       event
                       ${log-lib} )