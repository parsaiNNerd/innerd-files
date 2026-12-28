# Release builds are shrunk by R8. These classes are reached from native code
# or by name, which R8 cannot see.

# JNA: its native library looks up classes, fields and methods by name.
-keep class com.sun.jna.** { *; }
# Anything of ours that JNA maps: structures (fields read by name and order),
# callbacks and library interfaces (methods bound by name).
-keep class * implements com.sun.jna.** { *; }
# JNA has desktop-only code that mentions java.awt, which Android lacks.
-dontwarn java.awt.**

# The UniFFI bindings to the Rust core, which are the whole Rust bridge,
# including the PDF engine and its search callback.
-keep class io.github.parsainnerd.filemanager.core.** { *; }

# Keep viewer activities and media playback service declared in AndroidManifest.xml.
-keep class io.github.parsainnerd.filemanager.MediaViewerActivity { *; }
-keep class io.github.parsainnerd.filemanager.TextViewerActivity { *; }
-keep class io.github.parsainnerd.filemanager.MediaService { *; }
# Its media session callback, noisy-audio receiver and focus listener.
-keep class io.github.parsainnerd.filemanager.MediaService$* { *; }
# Office viewer, opened by VIEW intents. Its Rust bindings are in .core, kept above.
-keep class io.github.parsainnerd.filemanager.OfficeActivity { *; }
-keep class io.github.parsainnerd.filemanager.ArchiveViewerActivity { *; }

# Annotations such as @Structure.FieldOrder and generic types are read at run time.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
