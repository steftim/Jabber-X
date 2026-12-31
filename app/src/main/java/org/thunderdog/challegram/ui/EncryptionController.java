package org.thunderdog.challegram.ui;

import android.content.Context;
import android.view.View;

import org.drinkless.tdlib.TdApi;
import org.thunderdog.challegram.R;
import org.thunderdog.challegram.component.base.SettingView;
import org.thunderdog.challegram.core.Lang;
import org.thunderdog.challegram.telegram.Tdlib;
import org.thunderdog.challegram.theme.ColorId;
import org.thunderdog.challegram.tool.UI;
import org.thunderdog.challegram.navigation.ViewController;
import org.thunderdog.challegram.v.CustomRecyclerView;
import org.thunderdog.challegram.widget.PopupLayout;

import java.util.ArrayList;
import java.util.List;

import jabberx.core.ChatEncryption;
import jabberx.core.EncryptionKey;
import jabberx.core.GetChatEncryption;
import jabberx.core.GetXmppSettings;
import jabberx.core.KeyTrust;
import jabberx.core.RemoveOwnKey;
import jabberx.core.SetAvatarOpen;
import jabberx.core.SetChatEncryption;
import jabberx.core.SetEncryptByDefault;
import jabberx.core.SetKeyTrust;
import jabberx.core.SkipNewKeys;
import jabberx.core.SendUnencrypted;
import jabberx.core.XmppSettings;
import me.vkryl.core.collection.IntList;

/** Шифрування чату та ключі його учасників. Без аргументу: загальні налаштування й власні пристрої. */
public class EncryptionController extends RecyclerViewController<Long> implements View.OnClickListener {
  private SettingsAdapter adapter;
  private ChatEncryption state;
  private XmppSettings settings;

  public EncryptionController (Context context, Tdlib tdlib) {
    super(context, tdlib);
  }

  private long chatId () {
    Long chatId = getArguments();
    return chatId != null ? chatId : 0;
  }

  @Override
  public int getId () {
    return R.id.controller_encryption;
  }

  @Override
  public CharSequence getName () {
    return Lang.getString(chatId() != 0 ? R.string.XmppEncryption : R.string.XmppPrivacy);
  }

  @Override
  protected void onCreateView (Context context, CustomRecyclerView recyclerView) {
    adapter = new SettingsAdapter(this) {
      @Override
      protected void setValuedSetting (ListItem item, SettingView view, boolean isUpdate) {
        final int id = item.getId();
        if (id == R.id.btn_omemo) {
          view.getToggler().setRadioEnabled(settings != null && settings.encryptByDefault, isUpdate);
        } else if (id == R.id.btn_avatarOpen) {
          view.getToggler().setRadioEnabled(settings != null && settings.isAvatarOpen, isUpdate);
        } else if (id == R.id.btn_omemoKey) {
          EncryptionKey key = (EncryptionKey) item.getData();
          view.setData(key.fingerprint.isEmpty() ? Lang.getString(R.string.XmppKeyUnknown) : format(key.fingerprint));
        }
      }
    };
    recyclerView.setAdapter(adapter);
    build();
    load();
  }

  private void load () {
    if (chatId() == 0) {
      tdlib.send(new GetXmppSettings(), (result, error) -> runOnUiThreadOptional(() -> {
        settings = result;
        build();
      }));
    }
    // Ключі доводиться чекати від сервера співрозмовника, тож перемикач видно ще до них
    tdlib.send(new GetChatEncryption(chatId()), (result, error) -> runOnUiThreadOptional(() -> {
      if (error != null) {
        UI.showError(error);
      } else {
        state = result;
        build();
      }
    }));
  }

  private static String format (String fingerprint) {
    StringBuilder b = new StringBuilder(150);
    for (int i = 0; i < fingerprint.length(); i += 8) {
      if (i > 0) {
        b.append(i % 32 == 0 ? '\n' : ' ');
      }
      b.append(fingerprint, i, Math.min(i + 8, fingerprint.length()));
    }
    return b.toString();
  }

  private static int titleOf (EncryptionKey key) {
    if (key.isCurrent) {
      return R.string.XmppKeyCurrent;
    }
    switch (key.trust) {
      case VERIFIED: return R.string.XmppKeyVerified;
      case TRUSTED: return R.string.XmppKeyTrusted;
      case DISTRUSTED: return R.string.XmppKeyDistrusted;
      default: return key.fingerprint.isEmpty() ? R.string.XmppKeyUnused : R.string.XmppKeyUndecided;
    }
  }

  private static int iconOf (EncryptionKey key) {
    if (key.isCurrent) {
      return R.drawable.baseline_vpn_key_24;
    }
    switch (key.trust) {
      case VERIFIED: return R.drawable.baseline_check_circle_24;
      case TRUSTED: return R.drawable.baseline_lock_24;
      case DISTRUSTED: return R.drawable.baseline_block_24;
      default: return R.drawable.baseline_warning_24;
    }
  }

  private ListItem option (int id, int title, int mode) {
    return new ListItem(ListItem.TYPE_RADIO_OPTION, id, 0, title, R.id.btn_omemo, state != null && state.mode == mode);
  }

  private void build () {
    List<ListItem> items = new ArrayList<>();
    items.add(new ListItem(ListItem.TYPE_EMPTY_OFFSET_SMALL));
    if (chatId() == 0) {
      items.add(new ListItem(ListItem.TYPE_SHADOW_TOP));
      items.add(new ListItem(ListItem.TYPE_RADIO_SETTING, R.id.btn_avatarOpen, 0, R.string.XmppAvatarOpen));
      items.add(new ListItem(ListItem.TYPE_SHADOW_BOTTOM));
      items.add(new ListItem(ListItem.TYPE_DESCRIPTION, 0, 0, R.string.XmppAvatarOpenInfo));
    }
    items.add(new ListItem(ListItem.TYPE_SHADOW_TOP));
    if (chatId() == 0) {
      items.add(new ListItem(ListItem.TYPE_RADIO_SETTING, R.id.btn_omemo, 0, R.string.XmppEncryptByDefault));
    } else {
      items.add(option(R.id.btn_encryptionOff, R.string.XmppEncryptionNone, ChatEncryption.OFF));
      items.add(new ListItem(ListItem.TYPE_SEPARATOR_FULL));
      items.add(option(R.id.btn_encryptionOmemo, R.string.XmppEncryptionOmemo, ChatEncryption.OMEMO));
      if (state != null && state.hasPostQuantum) {
        items.add(new ListItem(ListItem.TYPE_SEPARATOR_FULL));
        items.add(option(R.id.btn_encryptionPq, R.string.XmppEncryptionPqFull, ChatEncryption.POST_QUANTUM));
      }
    }
    items.add(new ListItem(ListItem.TYPE_SHADOW_BOTTOM));
    if (chatId() == 0) {
      items.add(new ListItem(ListItem.TYPE_DESCRIPTION, 0, 0, R.string.XmppEncryptByDefaultInfo));
    } else if (state == null) {
      items.add(new ListItem(ListItem.TYPE_DESCRIPTION, 0, 0, R.string.LoadingInformation));
    } else if (!state.problem.isEmpty()) {
      items.add(new ListItem(ListItem.TYPE_DESCRIPTION, 0, 0, state.problem, false).setTextColorId(ColorId.textNegative));
    } else {
      items.add(new ListItem(ListItem.TYPE_DESCRIPTION, 0, 0, state.mode == ChatEncryption.POST_QUANTUM ? R.string.XmppEncryptChatInfoPq : state.mode == ChatEncryption.OMEMO ? R.string.XmppEncryptChatInfo : R.string.XmppEncryptChatInfoOff));
    }
    if (state != null) {
      String owner = null;
      for (EncryptionKey key : state.keys) {
        String group = key.jid + key.isPostQuantum;
        if (!group.equals(owner)) {
          if (owner != null) {
            items.add(new ListItem(ListItem.TYPE_SHADOW_BOTTOM));
          }
          owner = group;
          items.add(new ListItem(ListItem.TYPE_HEADER, 0, 0, key.isOwn ? Lang.getString(key.isPostQuantum ? R.string.XmppOwnKeysPq : R.string.XmppOwnKeys) : key.name, false));
          items.add(new ListItem(ListItem.TYPE_SHADOW_TOP));
        } else {
          items.add(new ListItem(ListItem.TYPE_SEPARATOR_FULL));
        }
        items.add(new ListItem(ListItem.TYPE_INFO_MULTILINE, R.id.btn_omemoKey, iconOf(key), titleOf(key), false).setData(key));
      }
      if (owner != null) {
        items.add(new ListItem(ListItem.TYPE_SHADOW_BOTTOM));
        items.add(new ListItem(ListItem.TYPE_DESCRIPTION, 0, 0, R.string.XmppKeysInfo));
      }
    }
    adapter.setItems(items, false);
  }

  /** Після відмови показує справжній стан замість перемкнутого. */
  private void change (TdApi.Function<TdApi.Ok> request) {
    tdlib.send(request, (ok, error) -> runOnUiThreadOptional(() -> {
      if (error != null) {
        UI.showError(error);
      }
      load();
    }));
  }

  @Override
  public void onClick (View v) {
    final int id = v.getId();
    if (id == R.id.btn_omemo) {
      change(new SetEncryptByDefault(adapter.toggleView(v)));
    } else if (id == R.id.btn_encryptionOff || id == R.id.btn_encryptionOmemo || id == R.id.btn_encryptionPq) {
      if (adapter.processToggle(v)) {
        change(new SetChatEncryption(chatId(), id == R.id.btn_encryptionPq ? ChatEncryption.POST_QUANTUM : id == R.id.btn_encryptionOmemo ? ChatEncryption.OMEMO : ChatEncryption.OFF));
      }
    } else if (id == R.id.btn_avatarOpen) {
      change(new SetAvatarOpen(adapter.toggleView(v)));
    } else if (id == R.id.btn_omemoKey) {
      showKey((EncryptionKey) ((ListItem) v.getTag()).getData());
    }
  }

  /** Питає, чи довіряти новим ключам; доки відповіді немає, повідомлення чекає. */
  public static PopupLayout askAboutKeys (ViewController<?> c, long chatId, EncryptionKey[] keys, boolean isSending) {
    StringBuilder info = new StringBuilder(Lang.getString(isSending ? R.string.XmppNewKeysSending : R.string.XmppNewKeys));
    // Довгий перелік зручніше читати на екрані ключів
    for (int i = 0; i < Math.min(keys.length, 3); i++) {
      info.append("\n\n").append(keys[i].isOwn ? Lang.getString(R.string.XmppOwnKeys) : keys[i].name).append('\n').append(format(keys[i].fingerprint));
    }
    if (keys.length > 3) {
      info.append("\n\n…");
    }
    final IntList ids = new IntList(4), icons = new IntList(4), colors = new IntList(4);
    final List<String> titles = new ArrayList<>();
    ids.append(R.id.btn_keyTrust); icons.append(R.drawable.baseline_check_circle_24); colors.append(OptionColor.BLUE);
    titles.add(Lang.getString(keys.length > 1 ? R.string.XmppNewKeysTrustAll : R.string.XmppNewKeysTrust));
    ids.append(R.id.btn_omemoKey); icons.append(R.drawable.baseline_vpn_key_24); colors.append(OptionColor.NORMAL);
    titles.add(Lang.getString(R.string.XmppNewKeysReview));
    if (!isSending) {
      ids.append(R.id.btn_keyDistrust); icons.append(R.drawable.baseline_block_24); colors.append(OptionColor.RED);
      titles.add(Lang.getString(R.string.XmppKeyDistrust));
    }
    // The bottom row appears right where people are about to tap to write, so it must be harmless
    ids.append(R.id.btn_cancel); icons.append(R.drawable.baseline_cancel_24); colors.append(OptionColor.NORMAL);
    titles.add(Lang.getString(isSending ? R.string.XmppNewKeysSkip : R.string.XmppNewKeysLater));
    return c.showOptions(info.toString(), ids.get(), titles.toArray(new String[0]), colors.get(), icons.get(), (itemView, id) -> {
      if (id == R.id.btn_keyTrust || id == R.id.btn_keyDistrust) {
        for (EncryptionKey key : keys) {
          c.tdlib().send(new SetKeyTrust(key.jid, key.device, key.isPostQuantum, id == R.id.btn_keyTrust ? KeyTrust.TRUSTED : KeyTrust.DISTRUSTED), (ok, error) -> { });
        }
      } else if (id == R.id.btn_omemoKey) {
        EncryptionController screen = new EncryptionController(c.context(), c.tdlib());
        screen.setArguments(chatId);
        c.navigateTo(screen);
      } else if (id == R.id.btn_cancel) {
        c.tdlib().send(new SkipNewKeys(chatId), (ok, error) -> { });
      }
      return true;
    });
  }

  /** Повідомлення не надіслано, бо співрозмовник не має ключів: відкрито воно піде лише зі згоди людини. */
  public static PopupLayout askAboutPlainText (ViewController<?> c, long chatId, String reason) {
    return c.showOptions(Lang.getString(R.string.XmppCannotEncrypt, reason),
      new int[] {R.id.btn_encryptionOff, R.id.btn_omemoKey, R.id.btn_cancel},
      new String[] {Lang.getString(R.string.XmppCannotEncryptSend), Lang.getString(R.string.XmppCannotEncryptSettings), Lang.getString(R.string.XmppNewKeysSkip)},
      new int[] {OptionColor.RED, OptionColor.NORMAL, OptionColor.NORMAL},
      new int[] {R.drawable.baseline_warning_24, R.drawable.baseline_vpn_key_24, R.drawable.baseline_cancel_24},
      (itemView, id) -> {
        if (id == R.id.btn_encryptionOff) {
          c.tdlib().client().send(new SendUnencrypted(chatId), c.tdlib().messageHandler());
        } else if (id == R.id.btn_omemoKey) {
          EncryptionController screen = new EncryptionController(c.context(), c.tdlib());
          screen.setArguments(chatId);
          c.navigateTo(screen);
        }
        return true;
      });
  }

  private void showKey (EncryptionKey key) {
    final IntList ids = new IntList(5), icons = new IntList(5), colors = new IntList(5);
    final List<String> titles = new ArrayList<>();
    final boolean isKnown = !key.fingerprint.isEmpty();
    if (!key.isCurrent && isKnown && key.trust != KeyTrust.VERIFIED) {
      ids.append(R.id.btn_keyVerify); icons.append(R.drawable.baseline_check_circle_24); colors.append(OptionColor.BLUE);
      titles.add(Lang.getString(R.string.XmppKeyVerify));
    }
    if (!key.isCurrent && isKnown && key.trust != KeyTrust.TRUSTED) {
      ids.append(R.id.btn_keyTrust); icons.append(R.drawable.baseline_lock_24); colors.append(OptionColor.NORMAL);
      titles.add(Lang.getString(R.string.XmppKeyTrust));
    }
    if (!key.isCurrent && key.trust != KeyTrust.DISTRUSTED) {
      ids.append(R.id.btn_keyDistrust); icons.append(R.drawable.baseline_block_24); colors.append(OptionColor.RED);
      titles.add(Lang.getString(R.string.XmppKeyDistrust));
    }
    if (isKnown) {
      ids.append(R.id.btn_keyCopy); icons.append(R.drawable.baseline_content_copy_24); colors.append(OptionColor.NORMAL);
      titles.add(Lang.getString(R.string.Copy));
    }
    if (!key.isCurrent && key.isOwn) {
      ids.append(R.id.btn_keyRemove); icons.append(R.drawable.baseline_delete_forever_24); colors.append(OptionColor.RED);
      titles.add(Lang.getString(R.string.XmppKeyRemove));
    }
    String info = key.jid + (isKnown ? "\n\n" + format(key.fingerprint) : "") + (key.isCurrent || !isKnown ? "" : "\n\n" + Lang.getString(R.string.XmppKeyHint));
    showOptions(info, ids.get(), titles.toArray(new String[0]), colors.get(), icons.get(), (itemView, id) -> {
      if (id == R.id.btn_keyVerify) {
        change(new SetKeyTrust(key.jid, key.device, key.isPostQuantum, KeyTrust.VERIFIED));
      } else if (id == R.id.btn_keyTrust) {
        change(new SetKeyTrust(key.jid, key.device, key.isPostQuantum, KeyTrust.TRUSTED));
      } else if (id == R.id.btn_keyDistrust) {
        change(new SetKeyTrust(key.jid, key.device, key.isPostQuantum, KeyTrust.DISTRUSTED));
      } else if (id == R.id.btn_keyCopy) {
        UI.copyText(key.fingerprint, R.string.CopiedText);
      } else if (id == R.id.btn_keyRemove) {
        change(new RemoveOwnKey(key.device, key.isPostQuantum));
      }
      return true;
    });
  }
}
