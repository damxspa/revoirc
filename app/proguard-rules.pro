# ProGuard rules for RevoIRC

-keepattributes SourceFile,LineNumberTable,Signature,*Annotation*

-optimizations !code/allocation/variable

# Keep RecyclerView EntryHolders
-keep public class * extends io.mrarm.irc.util.EntryRecyclerViewAdapter$EntryHolder {
    <init>(...);
}

# Keep Custom Views instantiated from XML
-keepclassmembers class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# Keep settings callback methods referenced via reflection
-keepclassmembers class * {
    @io.mrarm.irc.config.SettingChangeCallback <methods>;
    @io.mrarm.irc.config.UiSettingChangeCallback <methods>;
}

# Keep configuration models serialized with GSON
-keep class io.mrarm.irc.config.** { *; }
-keepclassmembers class io.mrarm.irc.config.** { *; }
-keep class io.mrarm.irc.ServerConnectionManager$ConnectedServerInfo { *; }
-keep class io.mrarm.irc.ServerConnectionManager$ConnectedServersList { *; }

# Keep chatlib DTOs
-keep class io.mrarm.chatlib.dto.** { *; }

# Third-party library warnings to ignore
-dontwarn org.spongycastle.**
-dontwarn org.junit.**
-dontwarn android.test.**

# GSON type adapters
-keep class * extends com.google.gson.TypeAdapter
-keep class * implements com.google.gson.TypeAdapterFactory
-keep class * implements com.google.gson.JsonSerializer
-keep class * implements com.google.gson.JsonDeserializer
