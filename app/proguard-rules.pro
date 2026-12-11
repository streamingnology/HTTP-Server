# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# Preserve JNI classes and fields accessed from native libhttpserver-jni.so
-keep class com.streamingnology.httpserver.HTTPServer {
    public com.streamingnology.httpserver.SafWebRootHelper$SafHttpResult resolveSafRequest(java.lang.String, java.lang.String);
    native <methods>;
}
-keep class com.streamingnology.httpserver.SafWebRootHelper$SafHttpResult {
    public int statusCode;
    public boolean isDirectory;
    public int fd;
    public java.lang.String mimeType;
    public java.lang.String htmlBody;
}
