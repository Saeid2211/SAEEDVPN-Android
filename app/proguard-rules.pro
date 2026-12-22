# The VPN core (libbox/go) ships its own consumer rules; keep our code readable in crash reports and safe from shrinking.
-keep class app.kalan.** { *; }
-keep class go.** { *; }
-keep class io.nekohasekai.** { *; }
-dontwarn org.slf4j.**
