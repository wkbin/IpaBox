# Keep JNI native callbacks and bridges
-keep class dev.ipabox.app.DisplayLink {
    native <methods>;
    static void onFrameSize();
}
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Keep Android entry points & Kotlin companion helpers called from Java
-keep class dev.ipabox.app.LogProvider { *; }
-keep class dev.ipabox.app.ContainerDocumentsProvider { *; }
-keep class androidx.core.content.FileProvider { *; }
-keep class dev.ipabox.app.DownloadService { *; }
-keep class dev.ipabox.app.DevBridgeService { *; }
-keep class dev.ipabox.app.ContainerKeepAliveService { *; }
-keep class dev.ipabox.app.SetupActivity$Companion {
    public java.lang.String installStep(android.content.Context);
}
-keep class dev.ipabox.app.SettingsActivity$Companion {
    public java.lang.String device(android.content.Context);
}

# Keep readable stack traces
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
