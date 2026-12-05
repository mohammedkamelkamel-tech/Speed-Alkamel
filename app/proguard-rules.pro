# R8 / ProGuard optimization rules for Alkamel-Speeds (com.alkamel.speeds)

# Keep Android entry points, VPN Service, Receivers, and Application
-keep class com.alkamel.speeds.AlkamelSpeedsApp { *; }
-keep class com.example.MainActivity { *; }
-keep class com.alkamel.speeds.vpn.SpeedLimiterVpnService { *; }
-keep class com.alkamel.speeds.receiver.BootReceiver { *; }
-keep class com.alkamel.speeds.receiver.ServiceRestartReceiver { *; }

# Keep ViewModels and Lifecycle constructors instantiated reflectively
-keep class com.alkamel.speeds.ui.SpeedLimiterViewModel {
    public <init>(android.app.Application);
}
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}
-keepclassmembers class * extends androidx.lifecycle.AndroidViewModel {
    <init>(...);
}

# Keep Preferences DataStore & Protobuf/Coroutines internals safely
-keep class androidx.datastore.** { *; }
-keepclassmembers class * extends androidx.datastore.preferences.protobuf.GeneratedMessageLite {
    <fields>;
}

# Keep Jetpack Compose runtime & model data classes cleanly
-keep class com.alkamel.speeds.model.** { *; }
-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations
-dontwarn androidx.datastore.**
-dontwarn kotlinx.coroutines.**
