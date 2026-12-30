-keep class cn.songyu.mall.BuildConfig { *; }
-keep class cn.songyu.mall.Phase2State { *; }
-keepattributes SourceFile,LineNumberTable
-keep class cn.songyu.mall.MainActivity { public <init>(); }
-assumenosideeffects class android.util.Log {
    public static int d(...);
    public static int v(...);
}
