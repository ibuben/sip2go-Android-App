# R8 rules for sip2go.
#
# Libraries (OkHttp, Firebase, AndroidX, Compose, coroutines, zxing) ship their
# own consumer rules. The app itself uses no reflection or serialization:
# JSON is read with org.json, and every Activity/Service/Receiver is kept
# through the manifest.

# Readable stack traces in crash reports (Play Console / logcat).
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Concentus (Java Opus) has no keep rules of its own; it uses no reflection,
# so it is fully optimizable. Silence warnings about optional JVM-only classes.
-dontwarn io.github.jaredmdobson.concentus.**
