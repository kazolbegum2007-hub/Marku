# Guest APKs reference the preview API by exact class name (they do not
# define it), so R8 must not rename/obfuscate these classes in release.
-keep class com.byteloomlabs.phoneide.previewapi.** { *; }
-keep class com.byteloomlabs.makru.preview.MakruPreviewActivity { *; }
