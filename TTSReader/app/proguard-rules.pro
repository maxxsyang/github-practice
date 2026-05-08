# 保留 TextToSpeech 相关类
-keep class android.speech.tts.** { *; }
# 保留讯飞 TTS 相关类（以防混淆后引擎无法识别）
-keep class com.iflytek.** { *; }
