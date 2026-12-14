# R8 rules for the XiNhan dock (release builds).
#
# The app has no third-party runtime code, and the manifest components
# (activities, the device-admin receiver) are kept by R8 automatically.

# Readable stack traces in logcat.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Custom views are built in code, but keep their constructors anyway so a
# future layout XML or Robolectric run can inflate them.
-keepclassmembers class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
