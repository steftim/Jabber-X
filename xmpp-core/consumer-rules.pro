# Describe читає поля TdApi через рефлексію
-keepclassmembers class org.drinkless.tdlib.TdApi$* { public <fields>; }
-keepnames class org.drinkless.tdlib.TdApi$*
# Smack створює ініціалізатори, провайдери та SASL-механізми за іменами класів із ресурсів
-keep class org.jivesoftware.smack.** { *; }
-keep class org.jivesoftware.smackx.** { *; }
-dontwarn org.jivesoftware.smack.**
-dontwarn org.xmlpull.**
-dontwarn org.minidns.**
# protobuf-lite звертається до полів повідомлень за іменами
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite { <fields>; }
-dontwarn org.bouncycastle.**
# Реалізацію кривої curve25519-java знаходить за назвою класу
-keep class org.whispersystems.curve25519.** { *; }
# Функції бібліотеки jabberx_pq знаходять клас за назвою
-keep class jabberx.core.PqNative { native <methods>; }
