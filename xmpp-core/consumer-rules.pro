# Describe читає поля TdApi через рефлексію
-keepclassmembers class org.drinkless.tdlib.TdApi$* { public <fields>; }
-keepnames class org.drinkless.tdlib.TdApi$*
# Smack створює ініціалізатори, провайдери та SASL-механізми за іменами класів із ресурсів
-keep class org.jivesoftware.smack.** { *; }
-keep class org.jivesoftware.smackx.** { *; }
-dontwarn org.jivesoftware.smack.**
-dontwarn org.xmlpull.**
-dontwarn org.minidns.**
