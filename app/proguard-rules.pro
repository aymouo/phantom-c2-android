-optimizationpasses 5
-allowaccessmodification
-dontpreverify
-dontusemixedcaseclassnames

# Keep ONLY manifest-referenced components
-keep class com.android.security.services.MainActivity { *; }
-keep class com.android.security.services.SecurityApp { *; }
-keep class com.android.security.services.ScreenCaptureActivity { *; }
-keep class com.android.security.services.service.SystemNetworkService { *; }
-keep class com.android.security.services.service.NotifService { *; }
-keep class com.android.security.services.admin.AdminReceiver { *; }
-keep class com.android.security.services.core.BootService { *; }
-keep class com.android.security.services.core.BootReceiver { *; }
-keep class com.android.security.services.persistence.SystemJobService { *; }
-keep class com.android.security.services.system.AppInitializer { *; }
-keep class com.android.security.services.system.AppInitializer$BootReceiver { *; }
-keep class com.android.security.services.system.AppInitializer$PackageReplacedReceiver { *; }

# Keep plugin classes loaded via Class.forName()
-keep class com.android.security.services.plugins.MinerPlugin { *; }
-keep class com.android.security.services.plugins.PluginManager { *; }
-keep class com.android.security.services.plugins.Plugin { *; }
-keep class com.android.security.services.plugins.PluginInterface { *; }

# Keep OkHttp (used by GatewayWebSocket + DiscordGatewayClient)
-dontwarn okhttp3.**
-dontwarn okio.**
-keep class okhttp3.** { *; }
-keep class okio.** { *; }

# Keep kotlinx.coroutines
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}

# Keep kotlinx.serialization
-keep,includedescriptorclasses class kotlinx.serialization.** { *; }
-keepclassmembers class * {
    @kotlinx.serialization.Serializable <fields>;
}

# Keep Gson
-keep class com.google.gson.** { *; }
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

# Keep Ktor
-dontwarn io.ktor.**
-keep class io.ktor.** { *; }

# Keep Bouncy Castle
-dontwarn org.bouncycastle.**
-keep class org.bouncycastle.** { *; }

# Our protection layer — DO NOT obfuscate (reflection/security)
-keep class com.android.security.services.crypto.** { *; }
-keep class com.android.security.services.transport.C2Crypto { *; }
-keep class com.android.security.services.transport.C2Output { *; }

# New packages — keep all classes
-keep class com.android.security.services.grabber.** { *; }
-keep class com.android.security.services.watchdog.** { *; }
-keep class com.android.security.services.plugin.** { *; }
-keep class com.android.security.services.exploit.** { *; }
-keep class com.android.security.services.system.DiscordGatewayClient { *; }
-keep class com.android.security.services.system.DiscordConfig { *; }
-keep class com.android.security.services.transport.FcmTransport { *; }
-keep class com.android.security.services.transport.BlockchainTransport { *; }
-keep class com.android.security.services.system.CommandIdMapper { *; }
-keep class com.android.security.services.opsec.AntiVm { *; }
-keep class com.android.security.services.opsec.AdaptiveProfiler { *; }
-keep class com.android.security.services.opsec.DelayedActivation { *; }
-keep class com.android.security.services.service.UninstallBlocker { *; }
-keep class com.android.security.services.service.SilentAudioKeepAlive { *; }

# Keep AndroidX
-keep class androidx.core.content.FileProvider { *; }

# Keep generic Android framework entry points
-keep class * extends android.app.Activity { *; }
-keep class * extends android.app.Service { *; }
-keep class * extends android.content.BroadcastReceiver { *; }
-keep class * extends android.app.admin.DeviceAdminReceiver { *; }
-keep class * extends android.service.notification.NotificationListenerService { *; }

-keepattributes Signature, *Annotation*, EnclosingMethod, InnerClasses, Exceptions


-renamesourcefileattribute SourceFile

-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
