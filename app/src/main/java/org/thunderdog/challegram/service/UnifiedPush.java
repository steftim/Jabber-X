package org.thunderdog.challegram.service;

import android.app.BroadcastOptions;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.util.Base64;

import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;
import org.thunderdog.challegram.BuildConfig;
import org.thunderdog.challegram.Log;
import org.thunderdog.challegram.R;
import org.thunderdog.challegram.core.Lang;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECPoint;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import jabberx.core.Core;

/**
 * Пробудження через UnifiedPush (специфікація AND_3) замість постійного з'єднання.
 * Зміст сповіщень не читається: він лише означає, що на сервері є щось нове.
 */
public final class UnifiedPush {
  private static final String DISTRIBUTOR = "org.unifiedpush.android.distributor.";
  private static final String CONNECTOR = "org.unifiedpush.android.connector.";

  private static final String KEY_PACKAGE = "package", KEY_TOKEN = "token", KEY_NODE = "node", KEY_PROBLEM = "problem";

  private static volatile Runnable stateListener;

  private UnifiedPush () { }

  private static SharedPreferences prefs (Context context) {
    return context.getSharedPreferences("unifiedpush", Context.MODE_PRIVATE);
  }

  private static String get (Context context, String key) {
    return prefs(context).getString(key, "");
  }

  public static void setStateListener (Runnable listener) {
    stateListener = listener;
  }

  /** Екран налаштувань чату закривається раніше за головний і не повинен вимикати його оновлення. */
  public static void removeStateListener (@Nullable Runnable listener) {
    if (listener != null && stateListener == listener) {
      stateListener = null;
    }
  }

  public static void stateChanged () {
    Runnable listener = stateListener;
    if (listener != null) {
      listener.run();
    }
  }

  public static List<String> distributors (Context context) {
    List<String> packages = new ArrayList<>();
    for (ResolveInfo info : context.getPackageManager().queryBroadcastReceivers(new Intent(DISTRIBUTOR + "REGISTER"), 0)) {
      if (!packages.contains(info.activityInfo.packageName)) {
        packages.add(info.activityInfo.packageName);
      }
    }
    return packages;
  }

  public static String nameOf (Context context, String packageName) {
    PackageManager manager = context.getPackageManager();
    try {
      return manager.getApplicationLabel(manager.getApplicationInfo(packageName, 0)).toString();
    } catch (PackageManager.NameNotFoundException e) {
      return packageName;
    }
  }

  public static CharSequence describe (Context context) {
    String packageName = get(context, KEY_PACKAGE);
    if (packageName.isEmpty()) {
      return Lang.getString(R.string.XmppDeliveryOwn);
    }
    String problem = get(context, KEY_PROBLEM);
    if (problem.isEmpty()) {
      problem = Core.getPushProblem();
    }
    if (!problem.isEmpty()) {
      return Lang.getString(R.string.XmppDeliveryProblem, problem);
    }
    return Lang.getString(Core.isPushReady() ? R.string.XmppDeliveryPush : R.string.XmppDeliveryWaiting, nameOf(context, packageName));
  }

  /** Викликається під час запуску процесу й час від часу: розповсюджувач міг зникнути або забути реєстрацію. */
  public static void start (Context context) {
    String packageName = get(context, KEY_PACKAGE);
    if (packageName.isEmpty()) {
      return;
    }
    if (!distributors(context).contains(packageName)) {
      // Лишається власне з'єднання
      prefs(context).edit().clear().apply();
      Core.setPush("");
      return;
    }
    if (get(context, KEY_PROBLEM).isEmpty()) {
      Core.setPush(get(context, KEY_NODE));
    }
    send(context, packageName, "REGISTER", get(context, KEY_TOKEN), null);
  }

  public static void register (Context context, String packageName) {
    if (!packageName.equals(get(context, KEY_PACKAGE))) {
      unregister(context);
      prefs(context).edit().putString(KEY_PACKAGE, packageName).putString(KEY_TOKEN, UUID.randomUUID().toString()).apply();
    }
    prefs(context).edit().remove(KEY_PROBLEM).apply();
    send(context, packageName, "REGISTER", get(context, KEY_TOKEN), null);
  }

  public static void unregister (Context context) {
    String packageName = get(context, KEY_PACKAGE), token = get(context, KEY_TOKEN);
    prefs(context).edit().clear().apply();
    Core.setPush("");
    if (!packageName.isEmpty()) {
      send(context, packageName, "UNREGISTER", token, null);
    }
  }

  private static void send (Context context, String packageName, String action, String token, @Nullable String messageId) {
    Intent intent = new Intent(DISTRIBUTOR + action)
      .setPackage(packageName)
      .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
      .putExtra("token", token)
      // Так відправника впізнають старіші розповсюджувачі
      .putExtra("application", context.getPackageName())
      .putExtra("pi", PendingIntent.getBroadcast(context, 0, new Intent().setPackage("org.unifiedpush.dummy_app"), PendingIntent.FLAG_IMMUTABLE));
    if (messageId != null) {
      intent.putExtra("id", messageId);
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      context.sendBroadcast(intent, null, BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle());
    } else {
      context.sendBroadcast(intent);
    }
  }

  private static String encode (byte[] bytes) {
    return Base64.encodeToString(bytes, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
  }

  private static void put (byte[] to, int end, BigInteger number) {
    byte[] bytes = number.toByteArray();
    int length = Math.min(bytes.length, 32);
    System.arraycopy(bytes, bytes.length - length, to, end - length, length);
  }

  /**
   * Вузол для шлюзу: адреса доставки та ключ, яким за RFC 8291 шифрують вміст.
   * Закритий ключ не зберігається, бо вміст нам не потрібен.
   */
  private static String createNode (String endpoint) throws GeneralSecurityException, JSONException {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
    generator.initialize(new ECGenParameterSpec("secp256r1"));
    ECPoint point = ((ECPublicKey) generator.generateKeyPair().getPublic()).getW();
    byte[] key = new byte[65];
    key[0] = 4;
    put(key, 33, point.getAffineX());
    put(key, 65, point.getAffineY());
    byte[] auth = new byte[16];
    new SecureRandom().nextBytes(auth);
    JSONObject json = new JSONObject().put("endpoint", endpoint).put("p256dh", encode(key)).put("auth", encode(auth));
    return encode(json.toString().getBytes(StandardCharsets.UTF_8));
  }

  public static final class Receiver extends BroadcastReceiver {
    @Override
    public void onReceive (Context context, Intent intent) {
      String action = intent.getAction(), token = intent.getStringExtra("token");
      if (action == null || !action.startsWith(CONNECTOR) || token == null || token.isEmpty() || !token.equals(get(context, KEY_TOKEN))) {
        return;
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        String sender = getSentFromPackage();
        if (sender != null && !sender.equals(get(context, KEY_PACKAGE))) {
          return;
        }
      }
      SharedPreferences prefs = prefs(context);
      switch (action.substring(CONNECTOR.length())) {
        case "NEW_ENDPOINT": {
          String endpoint = intent.getStringExtra("endpoint");
          if (endpoint == null || endpoint.length() > 1000 ||
            !(endpoint.startsWith("https://") || BuildConfig.DEBUG && endpoint.startsWith("http://"))) {
            return;
          }
          if (!endpoint.equals(prefs.getString("endpoint", ""))) {
            try {
              prefs.edit().putString(KEY_NODE, createNode(endpoint)).putString("endpoint", endpoint).apply();
            } catch (GeneralSecurityException | JSONException e) {
              Log.e("Cannot create push node", e);
              return;
            }
          }
          prefs.edit().remove(KEY_PROBLEM).apply();
          Core.setPush(prefs.getString(KEY_NODE, ""));
          break;
        }
        case "MESSAGE":
          ConnectionService.wake(context);
          break;
        case "REGISTRATION_FAILED": {
          String reason = intent.getStringExtra("reason");
          prefs.edit().putString(KEY_PROBLEM, reason != null ? reason : "REGISTRATION_FAILED").apply();
          Core.setPush("");
          break;
        }
        case "TEMP_UNAVAILABLE":
          prefs.edit().putString(KEY_PROBLEM, "TEMP_UNAVAILABLE").apply();
          Core.setPush("");
          break;
        case "UNREGISTERED":
          prefs.edit().clear().apply();
          Core.setPush("");
          break;
      }
      String id = intent.getStringExtra("id"), packageName = get(context, KEY_PACKAGE);
      if (id != null && !packageName.isEmpty()) {
        send(context, packageName, "MESSAGE_ACK", token, id);
      }
      stateChanged();
    }
  }

  /** До неї під'єднується розповсюджувач, щоб система дозволила нам працювати у фоні. */
  public static final class RaiseService extends Service {
    private final IBinder binder = new Binder();

    @Override
    public IBinder onBind (Intent intent) {
      return binder;
    }
  }
}
