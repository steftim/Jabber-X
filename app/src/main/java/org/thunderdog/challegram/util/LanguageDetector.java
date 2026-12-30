package org.thunderdog.challegram.util;

import android.content.Context;
import android.os.Build;
import android.view.textclassifier.TextClassificationManager;
import android.view.textclassifier.TextLanguage;

import androidx.annotation.Nullable;

import org.thunderdog.challegram.Log;
import org.thunderdog.challegram.core.Background;
import org.thunderdog.challegram.tool.UI;

import me.vkryl.core.lambda.RunnableData;

public class LanguageDetector {
  public static void detectLanguage (Context context, String text, RunnableData<String> onSuccess, @Nullable RunnableData<Throwable> onFail) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
      if (onFail != null) {
        onFail.runWithData(new IllegalStateException("Not available on this Android version."));
      }
      return;
    }
    // TextClassifier вбудовано в Android; його не можна викликати з головного потоку
    Background.instance().post(() -> {
      try {
        TextClassificationManager manager = context.getSystemService(TextClassificationManager.class);
        TextLanguage result = manager.getTextClassifier().detectLanguage(new TextLanguage.Request.Builder(text).build());
        String language = result.getLocaleHypothesisCount() > 0 ? result.getLocale(0).getLanguage() : "und";
        UI.post(() -> onSuccess.runWithData(language));
      } catch (Throwable t) {
        Log.w("LanguageDetector failure", t);
        if (onFail != null) {
          UI.post(() -> onFail.runWithData(t));
        }
      }
    });
  }

}
