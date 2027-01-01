package org.thunderdog.challegram.ui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;

import androidx.annotation.Nullable;
import androidx.recyclerview.widget.RecyclerView;

import org.drinkless.tdlib.TdApi;
import org.thunderdog.challegram.Log;
import org.thunderdog.challegram.R;
import org.thunderdog.challegram.config.Config;
import org.thunderdog.challegram.core.Lang;
import org.thunderdog.challegram.navigation.BackHeaderButton;
import org.thunderdog.challegram.telegram.Tdlib;
import org.thunderdog.challegram.theme.ColorId;
import org.thunderdog.challegram.widget.MaterialEditTextGroup;

import java.util.ArrayList;
import java.util.List;

import jabberx.core.Address;
import jabberx.core.OpenJid;
import jabberx.core.SignIn;
import me.vkryl.android.widget.FrameLayoutFix;
import me.vkryl.core.StringUtils;

/** Вхід за адресою XMPP або, з {@link #MODE_ADD_CONTACT}, додавання контакту. */
public class JidController extends EditBaseController<Void> implements SettingsAdapter.TextChangeListener {
  public static final int MODE_LOGIN = 0;
  public static final int MODE_ADD_CONTACT = 1;

  private int mode = MODE_LOGIN;
  private boolean isAccountAdd;

  private SettingsAdapter adapter;
  private ListItem jidItem, secondItem, hintItem;
  private @Nullable ListItem serverItem;

  public JidController (Context context, Tdlib tdlib) {
    super(context, tdlib);
  }

  public JidController setMode (int mode) {
    this.mode = mode;
    return this;
  }

  public void setIsAccountAdd (boolean isAccountAdd) {
    this.isAccountAdd = isAccountAdd;
  }

  public boolean isAccountAdd () {
    return isAccountAdd;
  }

  @Override
  public int getId () {
    return R.id.controller_jid;
  }

  @Override
  public CharSequence getName () {
    return Lang.getString(mode == MODE_ADD_CONTACT ? R.string.AddContact : isAccountAdd ? R.string.AddAccount : R.string.XmppLogin);
  }

  @Override
  public boolean isUnauthorized () {
    return mode == MODE_LOGIN;
  }

  @Override
  protected int getBackButton () {
    return mode == MODE_ADD_CONTACT || isAccountAdd || (!Config.REMOVE_INTRO && stackSize() > 0 && stackItemAt(0) instanceof IntroController) ?
      BackHeaderButton.TYPE_BACK : BackHeaderButton.TYPE_NONE;
  }

  @Override
  protected void onCreateView (Context context, FrameLayoutFix contentView, RecyclerView recyclerView) {
    final boolean isLogin = mode == MODE_LOGIN;
    adapter = new SettingsAdapter(this) {
      @Override
      protected void modifyEditText (ListItem item, ViewGroup parent, MaterialEditTextGroup editText) {
        final int id = item.getId();
        if (id == R.id.edit_jid) {
          editText.getEditText().setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        } else if (id == R.id.edit_jid_password) {
          editText.getEditText().setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
          editText.getEditText().setTransformationMethod(PasswordTransformationMethod.getInstance());
        } else if (id == R.id.edit_jid_server) {
          editText.getEditText().setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        } else {
          editText.getEditText().setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PERSON_NAME | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        }
      }
    };
    adapter.setLockFocusOn(this, true);
    adapter.setTextChangeListener(this);

    final SimpleEditorActionListener done = new SimpleEditorActionListener(EditorInfo.IME_ACTION_DONE, this);
    List<ListItem> items = new ArrayList<>();
    items.add(jidItem = new ListItem(ListItem.TYPE_EDITTEXT, R.id.edit_jid, 0, R.string.XmppAddress));
    if (isLogin) {
      items.add(secondItem = new ListItem(ListItem.TYPE_EDITTEXT_NO_PADDING, R.id.edit_jid_password, 0, R.string.login_Password).setOnEditorActionListener(done));
      items.add(serverItem = new ListItem(ListItem.TYPE_EDITTEXT_NO_PADDING, R.id.edit_jid_server, 0, R.string.XmppServer).setOnEditorActionListener(done));
    } else {
      items.add(secondItem = new ListItem(ListItem.TYPE_EDITTEXT_NO_PADDING, R.id.edit_jid_name, 0, R.string.XmppContactName).setOnEditorActionListener(done));
    }
    items.add(hintItem = new ListItem(ListItem.TYPE_DESCRIPTION, R.id.text_title, 0, defaultHint(), false).setTextColorId(ColorId.textLight));
    adapter.setItems(items, false);
    recyclerView.setOverScrollMode(View.OVER_SCROLL_NEVER);
    recyclerView.setAdapter(adapter);
    setDoneIcon(isLogin ? R.drawable.baseline_arrow_forward_24 : R.drawable.baseline_check_24);
  }

  private String defaultHint () {
    return Lang.getString(mode == MODE_LOGIN ? R.string.XmppLoginHint : R.string.XmppContactHint);
  }

  private void setHint (CharSequence text, boolean isError) {
    hintItem.setString(text);
    hintItem.setTextColorId(isError ? ColorId.textNegative : ColorId.textLight);
    adapter.updateSimpleItemById(R.id.text_title);
  }

  private static String valueOf (@Nullable ListItem item) {
    String value = item != null ? item.getStringValue() : null;
    return value != null ? value : "";
  }

  @Override
  public void onTextChanged (int id, ListItem item, MaterialEditTextGroup v) {
    setDoneVisible(Address.isValid(valueOf(jidItem)) && (mode == MODE_ADD_CONTACT || !valueOf(secondItem).isEmpty()));
  }

  @Override
  public void onFocus () {
    super.onFocus();
    if (mode == MODE_LOGIN && Config.REMOVE_INTRO) {
      destroyStackItemById(R.id.controller_intro);
    }
  }

  @Override
  protected void onProgressStateChanged (boolean inProgress) {
    if (mode == MODE_LOGIN) {
      setStackLocked(inProgress);
    }
  }

  @Override
  protected boolean onDoneClick () {
    if (isInProgress() || !isDoneVisible()) {
      return true;
    }
    if (mode == MODE_LOGIN) {
      signIn("", false);
    } else {
      addContact();
    }
    return true;
  }

  private void signIn (String trustedCertificate, boolean allowsUnbound) {
    String host = valueOf(serverItem).trim();
    int port = 0;
    // Рівно одна двокрапка: інакше це адреса IPv6 без порту
    int colon = host.lastIndexOf(':');
    if (colon != -1 && host.indexOf(':') == colon) {
      port = StringUtils.parseInt(host.substring(colon + 1));
      host = host.substring(0, colon);
      if (port <= 0 || port > 65535) {
        setHint(Lang.getString(R.string.XmppServerInvalid), true);
        return;
      }
    }
    setHint(defaultHint(), false);
    setInProgress(true);
    SignIn request = new SignIn(valueOf(jidItem).trim(), valueOf(secondItem), host, port, trustedCertificate, allowsUnbound);
    tdlib.client().send(request, result -> runOnUiThreadOptional(() -> {
      setInProgress(false);
      if (!(result instanceof TdApi.Error)) {
        requestBackgroundWork();
        return;
      }
      TdApi.Error error = (TdApi.Error) result;
      if (error.code == SignIn.ERROR_CERTIFICATE) {
        confirmCertificate(error.message, allowsUnbound);
      } else if (error.code == SignIn.ERROR_BINDING) {
        openAlert(R.string.XmppBindingTitle, Lang.getString(R.string.XmppBindingText), Lang.getString(R.string.XmppBindingContinue), (dialog, which) -> signIn(trustedCertificate, true), 0);
      } else if (error.code == 401) {
        setHint(Lang.getString(R.string.XmppWrongPassword), true);
      } else {
        setHint(Lang.getString(R.string.XmppConnectionFailed, error.message), true);
      }
    }));
  }

  private void confirmCertificate (String fingerprint, boolean allowsUnbound) {
    openAlert(R.string.XmppCertificateTitle, Lang.getString(R.string.XmppCertificateText, fingerprint.replaceAll("(.{4})", "$1 ").trim()),
      Lang.getString(R.string.XmppCertificateTrust), (dialog, which) -> signIn(fingerprint, allowsUnbound), 0);
  }

  /** Без цього дозволу Android у режимі сну забирає мережу, і повідомлення приходять із запізненням. */
  @SuppressLint("BatteryLife")
  private void requestBackgroundWork () {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
      return; // Режим сну з'явився лише в Android 6
    }
    PowerManager manager = (PowerManager) context().getSystemService(Context.POWER_SERVICE);
    if (manager == null || manager.isIgnoringBatteryOptimizations(context().getPackageName())) {
      return;
    }
    try {
      context().startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + context().getPackageName())));
    } catch (Throwable t) {
      Log.w("Cannot request battery optimization exemption", t);
    }
  }

  private void addContact () {
    setInProgress(true);
    tdlib.client().send(new OpenJid(valueOf(jidItem), valueOf(secondItem), true), result -> runOnUiThreadOptional(() -> {
      setInProgress(false);
      if (result instanceof TdApi.Error) {
        setHint(((TdApi.Error) result).message, true);
      } else {
        tdlib.ui().openChat(this, ((TdApi.Chat) result).id, null);
      }
    }));
  }
}
