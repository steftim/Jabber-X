package org.thunderdog.challegram.ui;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.view.View;

import org.drinkless.tdlib.TdApi;
import org.thunderdog.challegram.Log;
import org.thunderdog.challegram.R;
import org.thunderdog.challegram.U;
import org.thunderdog.challegram.component.base.SettingView;
import org.thunderdog.challegram.core.Background;
import org.thunderdog.challegram.core.Lang;
import org.thunderdog.challegram.sync.BackupTask;
import org.thunderdog.challegram.telegram.Tdlib;
import org.thunderdog.challegram.theme.ColorId;
import org.thunderdog.challegram.tool.Intents;
import org.thunderdog.challegram.tool.UI;
import org.thunderdog.challegram.navigation.ViewController;
import org.thunderdog.challegram.v.CustomRecyclerView;
import org.thunderdog.challegram.widget.MaterialEditTextGroup;
import org.thunderdog.challegram.widget.PopupLayout;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import jabberx.core.AddPgpKey;
import jabberx.core.ChatEncryption;
import jabberx.core.CreatePgpKey;
import jabberx.core.DeletePgpKey;
import jabberx.core.EncryptionKey;
import jabberx.core.BackupSchedule;
import jabberx.core.ExportBackup;
import jabberx.core.GetBackupSchedule;
import jabberx.core.SetBackupSchedule;
import jabberx.core.ExportPgpKey;
import jabberx.core.GetChatEncryption;
import jabberx.core.GetXmppSettings;
import jabberx.core.ImportBackup;
import jabberx.core.ImportPgpKey;
import jabberx.core.KeyTrust;
import jabberx.core.RemoveOwnKey;
import jabberx.core.SetAvatarOpen;
import jabberx.core.SetChatEncryption;
import jabberx.core.SetEncryptByDefault;
import jabberx.core.SetShowContacts;
import jabberx.core.SetKeyTrust;
import jabberx.core.SkipNewKeys;
import jabberx.core.SendPgpKey;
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
        } else if (id == R.id.btn_keepMessages) {
          view.getToggler().setRadioEnabled(settings != null && settings.keepsMessages, isUpdate);
        } else if (id == R.id.btn_showContacts) {
          view.getToggler().setRadioEnabled(settings != null && settings.showsContacts, isUpdate);
        } else if (id == R.id.btn_signInProtection) {
          view.setData(settings == null || settings.signInMethod.isEmpty() ? Lang.getString(R.string.LoadingInformation) :
            Lang.getString(settings.isProtectionLost ? R.string.XmppSignInLost : settings.isSignInProtected ? R.string.XmppSignInProtected : R.string.XmppSignInOpen, settings.signInMethod));
        } else if (id == R.id.btn_backupSchedule) {
          view.setData(describeSchedule());
        } else if (id == R.id.btn_omemoKey) {
          EncryptionKey key = (EncryptionKey) item.getData();
          view.setData(key.fingerprint.isEmpty() ? Lang.getString(R.string.XmppKeyUnknown) : format(key));
        }
      }
    };
    recyclerView.setAdapter(adapter);
    build();
    load();
  }

  private void load () {
    if (chatId() == 0) {
      tdlib.send(new GetBackupSchedule(), (result, error) -> runOnUiThreadOptional(() -> {
        schedule = result;
        adapter.updateValuedSettingById(R.id.btn_backupSchedule);
      }));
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

  /** Назва виду шифрування в профілі чату. */
  public static int nameOf (int mode) {
    switch (mode) {
      case ChatEncryption.OFF: return R.string.XmppEncryptionOff;
      case ChatEncryption.POST_QUANTUM: return R.string.XmppEncryptionPq;
      case ChatEncryption.OPENPGP: return R.string.XmppEncryptionPgp;
      default: return R.string.XmppEncryptionOn;
    }
  }

  private static int infoOf (int mode) {
    switch (mode) {
      case ChatEncryption.OFF: return R.string.XmppEncryptChatInfoOff;
      case ChatEncryption.POST_QUANTUM: return R.string.XmppEncryptChatInfoPq;
      case ChatEncryption.OPENPGP: return R.string.XmppEncryptChatInfoPgp;
      default: return R.string.XmppEncryptChatInfo;
    }
  }

  private static int ownKeysOf (int mode) {
    return mode == ChatEncryption.OPENPGP ? R.string.XmppPgpOwn : mode == ChatEncryption.POST_QUANTUM ? R.string.XmppOwnKeysPq : R.string.XmppOwnKeys;
  }

  /** Відбитки OpenPGP показуються так само, як у GnuPG та OpenKeychain: інакше їх важко звірити. */
  private static String format (EncryptionKey key) {
    final boolean isPgp = key.mode == ChatEncryption.OPENPGP;
    final String fingerprint = isPgp ? key.fingerprint.toUpperCase(java.util.Locale.ROOT) : key.fingerprint;
    final int size = isPgp ? 4 : 8, line = isPgp ? 20 : 32;
    StringBuilder b = new StringBuilder(150);
    for (int i = 0; i < fingerprint.length(); i += size) {
      if (i > 0) {
        b.append(i % line == 0 ? " \n" : " ");
      }
      b.append(fingerprint, i, Math.min(i + size, fingerprint.length()));
    }
    return b.toString();
  }

  private static int titleOf (EncryptionKey key) {
    if (key.isCurrent) {
      return key.mode == ChatEncryption.OPENPGP ? R.string.XmppPgpCurrent : R.string.XmppKeyCurrent;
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
      items.add(new ListItem(ListItem.TYPE_VALUED_SETTING_COMPACT, R.id.btn_signInProtection, R.drawable.baseline_lock_24, R.string.XmppSignIn));
      items.add(new ListItem(ListItem.TYPE_SEPARATOR));
      items.add(new ListItem(ListItem.TYPE_SETTING, R.id.btn_changePassword, R.drawable.baseline_vpn_key_24, R.string.XmppChangePassword));
      items.add(new ListItem(ListItem.TYPE_SHADOW_BOTTOM));
      items.add(new ListItem(ListItem.TYPE_DESCRIPTION, 0, 0, settings != null && settings.isProtectionLost ? R.string.XmppSignInLostInfo : R.string.XmppSignInInfo));
      items.add(new ListItem(ListItem.TYPE_SHADOW_TOP));
      items.add(new ListItem(ListItem.TYPE_RADIO_SETTING, R.id.btn_showContacts, 0, R.string.XmppShowContacts));
      items.add(new ListItem(ListItem.TYPE_SHADOW_BOTTOM));
      items.add(new ListItem(ListItem.TYPE_DESCRIPTION, 0, 0, R.string.XmppShowContactsInfo));
      items.add(new ListItem(ListItem.TYPE_SHADOW_TOP));
      items.add(new ListItem(ListItem.TYPE_RADIO_SETTING, R.id.btn_avatarOpen, 0, R.string.XmppAvatarOpen));
      items.add(new ListItem(ListItem.TYPE_SHADOW_BOTTOM));
      items.add(new ListItem(ListItem.TYPE_DESCRIPTION, 0, 0, R.string.XmppAvatarOpenInfo));
      items.add(new ListItem(ListItem.TYPE_SHADOW_TOP));
      items.add(new ListItem(ListItem.TYPE_RADIO_SETTING, R.id.btn_keepMessages, 0, R.string.KeepMessages));
      if (settings != null && settings.keepsMessages) {
        items.add(new ListItem(ListItem.TYPE_SEPARATOR_FULL));
        items.add(new ListItem(ListItem.TYPE_SETTING, R.id.btn_keptMessages, 0, R.string.KeptMessages));
      }
      items.add(new ListItem(ListItem.TYPE_SHADOW_BOTTOM));
      items.add(new ListItem(ListItem.TYPE_DESCRIPTION, 0, 0, R.string.KeepMessagesInfo));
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
      items.add(new ListItem(ListItem.TYPE_SEPARATOR_FULL));
      items.add(option(R.id.btn_encryptionPgp, R.string.XmppEncryptionPgp, ChatEncryption.OPENPGP));
    }
    items.add(new ListItem(ListItem.TYPE_SHADOW_BOTTOM));
    if (chatId() == 0) {
      items.add(new ListItem(ListItem.TYPE_DESCRIPTION, 0, 0, R.string.XmppEncryptByDefaultInfo));
    } else if (state == null) {
      items.add(new ListItem(ListItem.TYPE_DESCRIPTION, 0, 0, R.string.LoadingInformation));
    } else {
      if (!state.problem.isEmpty()) {
        items.add(new ListItem(ListItem.TYPE_DESCRIPTION, 0, 0, state.problem, false).setTextColorId(ColorId.textNegative));
      }
      if (state.problem.isEmpty() || state.mode == ChatEncryption.OPENPGP) {
        items.add(new ListItem(ListItem.TYPE_DESCRIPTION, 0, 0, infoOf(state.mode)));
      }
      if (state.mode == ChatEncryption.OPENPGP) {
        items.add(new ListItem(ListItem.TYPE_SHADOW_TOP));
        boolean hasKey = ownPgp() != null;
        items.add(new ListItem(ListItem.TYPE_SETTING, hasKey ? R.id.btn_pgpSend : R.id.btn_pgpCreate, hasKey ? R.drawable.baseline_send_24 : R.drawable.baseline_vpn_key_24, hasKey ? R.string.XmppPgpSend : R.string.XmppPgpCreate));
        if (!hasKey) {
          items.add(new ListItem(ListItem.TYPE_SEPARATOR));
          items.add(new ListItem(ListItem.TYPE_SETTING, R.id.btn_pgpImport, R.drawable.baseline_file_download_24, R.string.XmppPgpImport));
        }
        if (tdlib.isUserChat(chatId())) {
          items.add(new ListItem(ListItem.TYPE_SEPARATOR));
          items.add(new ListItem(ListItem.TYPE_SETTING, R.id.btn_pgpAdd, R.drawable.baseline_add_24, R.string.XmppPgpAdd));
        }
        items.add(new ListItem(ListItem.TYPE_SHADOW_BOTTOM));
      }
    }
    if (state != null) {
      String owner = null;
      for (EncryptionKey key : state.keys) {
        if (chatId() == 0 && key.mode == ChatEncryption.OPENPGP) {
          continue;
        }
        String group = key.jid + key.mode;
        if (!group.equals(owner)) {
          if (owner != null) {
            items.add(new ListItem(ListItem.TYPE_SHADOW_BOTTOM));
          }
          owner = group;
          items.add(new ListItem(ListItem.TYPE_HEADER, 0, 0, key.isOwn ? Lang.getString(ownKeysOf(key.mode)) : key.name, false));
          items.add(new ListItem(ListItem.TYPE_SHADOW_TOP));
        } else {
          items.add(new ListItem(ListItem.TYPE_SEPARATOR_FULL));
        }
        items.add(new ListItem(ListItem.TYPE_INFO_MULTILINE, R.id.btn_omemoKey, iconOf(key), titleOf(key), false).setData(key));
      }
      if (owner != null) {
        items.add(new ListItem(ListItem.TYPE_SHADOW_BOTTOM));
        items.add(new ListItem(ListItem.TYPE_DESCRIPTION, 0, 0, state.mode == ChatEncryption.OPENPGP ? R.string.XmppPgpKeysInfo : R.string.XmppKeysInfo));
      }
      if (chatId() == 0) {
        items.add(new ListItem(ListItem.TYPE_HEADER, 0, 0, R.string.XmppBackup));
        items.add(new ListItem(ListItem.TYPE_SHADOW_TOP));
        items.add(new ListItem(ListItem.TYPE_SETTING, R.id.btn_backupImport, R.drawable.baseline_file_download_24, R.string.XmppBackupImport));
        items.add(new ListItem(ListItem.TYPE_SEPARATOR));
        items.add(new ListItem(ListItem.TYPE_SETTING, R.id.btn_backupExport, R.drawable.baseline_lock_24, R.string.XmppBackupExport));
        items.add(new ListItem(ListItem.TYPE_SEPARATOR));
        items.add(new ListItem(ListItem.TYPE_VALUED_SETTING_COMPACT, R.id.btn_backupSchedule, R.drawable.baseline_access_time_24, R.string.XmppBackupSchedule));
        items.add(new ListItem(ListItem.TYPE_SHADOW_BOTTOM));
        items.add(new ListItem(ListItem.TYPE_DESCRIPTION, 0, 0, R.string.XmppBackupInfo));
        addPgp(items);
      }
    }
    // Список будується наново, але людина має лишитися там, де була
    final androidx.recyclerview.widget.LinearLayoutManager manager = (androidx.recyclerview.widget.LinearLayoutManager) getRecyclerView().getLayoutManager();
    final int position = manager.findFirstVisibleItemPosition();
    final View view = position > 0 ? manager.findViewByPosition(position) : null;
    final int offset = view != null ? view.getTop() : 0;
    adapter.setItems(items, false);
    if (view != null) {
      manager.scrollToPositionWithOffset(position, offset);
    }
  }

  private EncryptionKey ownPgp () {
    for (EncryptionKey key : state.keys) {
      if (key.mode == ChatEncryption.OPENPGP && key.isCurrent) {
        return key;
      }
    }
    return null;
  }

  private void addPgp (List<ListItem> items) {
    EncryptionKey key = ownPgp();
    items.add(new ListItem(ListItem.TYPE_HEADER, 0, 0, R.string.XmppPgp));
    items.add(new ListItem(ListItem.TYPE_SHADOW_TOP));
    if (key != null) {
      items.add(new ListItem(ListItem.TYPE_INFO_MULTILINE, R.id.btn_omemoKey, iconOf(key), titleOf(key), false).setData(key));
      items.add(new ListItem(ListItem.TYPE_SEPARATOR));
      items.add(new ListItem(ListItem.TYPE_SETTING, R.id.btn_pgpShare, R.drawable.baseline_share_24, R.string.XmppPgpShare));
      items.add(new ListItem(ListItem.TYPE_SEPARATOR));
      items.add(new ListItem(ListItem.TYPE_SETTING, R.id.btn_pgpBackup, R.drawable.baseline_file_download_24, R.string.XmppPgpBackup));
      items.add(new ListItem(ListItem.TYPE_SEPARATOR));
      items.add(new ListItem(ListItem.TYPE_SETTING, R.id.btn_pgpDelete, R.drawable.baseline_delete_forever_24, R.string.XmppPgpDelete).setTextColorId(ColorId.textNegative));
    } else {
      items.add(new ListItem(ListItem.TYPE_SETTING, R.id.btn_pgpCreate, R.drawable.baseline_vpn_key_24, R.string.XmppPgpCreate));
      items.add(new ListItem(ListItem.TYPE_SEPARATOR));
      items.add(new ListItem(ListItem.TYPE_SETTING, R.id.btn_pgpImport, R.drawable.baseline_file_download_24, R.string.XmppPgpImport));
    }
    items.add(new ListItem(ListItem.TYPE_SHADOW_BOTTOM));
    items.add(new ListItem(ListItem.TYPE_DESCRIPTION, 0, 0, key != null ? R.string.XmppPgpInfo : R.string.XmppPgpInfoNone));
  }

  // Резервна копія

  private static final int MIN_PASSWORD = 8;
  /** Копія проходить через один тимчасовий файл, тож одночасно обробляється лише одна. */
  private static final java.util.concurrent.atomic.AtomicBoolean isBackupBusy = new java.util.concurrent.atomic.AtomicBoolean();

  private boolean startBackup () {
    if (isBackupBusy.compareAndSet(false, true)) {
      return true;
    }
    UI.showToast(R.string.XmppBackupBusy, android.widget.Toast.LENGTH_SHORT);
    return false;
  }

  private File backupFile () {
    return new File(context.getCacheDir(), "backup.ceb");
  }

  private void finishBackup () {
    File file = backupFile();
    if (file.exists() && !file.delete()) {
      Log.w("Cannot delete the temporary copy");
    }
    isBackupBusy.set(false);
  }

  private static void copy (InputStream in, OutputStream out) throws IOException {
    if (in == null || out == null) {
      throw new IOException();
    }
    byte[] buffer = new byte[65536];
    int n;
    while ((n = in.read(buffer)) != -1) {
      out.write(buffer, 0, n);
    }
  }

  private void pickBackup () {
    Intent intent = new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
    openDocument(intent, Intents.ACTIVITY_RESULT_KEY_OPEN, uri -> {
      if (!startBackup()) {
        return;
      }
      // Файл може бути великим або лежати в хмарі
      Background.instance().post(() -> {
        try (InputStream in = context.getContentResolver().openInputStream(uri); OutputStream out = new FileOutputStream(backupFile())) {
          copy(in, out);
        } catch (IOException | SecurityException e) {
          Log.e("Cannot read the copy", e);
          finishBackup();
          UI.showToast(R.string.AccessError, android.widget.Toast.LENGTH_SHORT);
          return;
        }
        isBackupBusy.set(false);
        UI.post(() -> askBackupPassword(false));
      });
    });
  }

  /** Якщо людина передумала, у кеші лишається зашифрована копія; її замінить наступна. */
  private void askBackupPassword (boolean isWrong) {
    if (isDestroyed()) {
      return;
    }
    if (isWrong) {
      UI.showToast(R.string.XmppPgpWrongPassphrase, android.widget.Toast.LENGTH_SHORT);
    }
    askPassphrase(R.string.XmppBackupPassword, R.string.XmppBackupPasswordHint, (inputView, result) -> {
      if (result.isEmpty() || !startBackup()) {
        return false;
      }
      importBackup(result);
      return true;
    });
  }

  private void importBackup (String password) {
    UI.showToast(R.string.XmppBackupReading, android.widget.Toast.LENGTH_LONG);
    tdlib.send(new ImportBackup(backupFile().getPath(), password), (result, error) -> UI.post(() -> {
      if (error != null && error.code == ImportBackup.ERROR_PASSPHRASE) {
        isBackupBusy.set(false);
        askBackupPassword(true);
        return;
      }
      finishBackup();
      if (error != null) {
        UI.showError(error);
        return;
      }
      if (!isDestroyed()) {
        load(); // у копії міг бути ключ OpenPGP
      }
      SpannableStringBuilder text = new SpannableStringBuilder(Lang.pluralBold(R.string.XmppBackupImported, result.messages));
      if (result.files > 0) {
        text.append("\n\n").append(Lang.pluralBold(R.string.XmppBackupFiles, result.files));
      }
      if (!result.hasKeys) {
        text.append("\n\n").append(Lang.getString(R.string.XmppBackupNoKeys));
      }
      if (result.missingGroups > 0) {
        text.append("\n\n").append(Lang.pluralBold(R.string.XmppBackupGroups, result.missingGroups));
      }
      showBackupResult(text);
    }));
  }

  private void showBackupResult (CharSequence text) {
    if (!isDestroyed()) {
      openAlert(R.string.XmppBackup, text);
    }
  }

  /** Conversations відкидає копію, у якій є щось незнайоме, тож для нього вона окрема. */
  private void askBackupExport () {
    showOptions(Lang.getString(R.string.XmppBackupKinds), new int[] {R.id.btn_backupFull, R.id.btn_backupConversations},
      new String[] {Lang.getString(R.string.XmppBackupFull), Lang.getString(R.string.XmppBackupConversations)}, null,
      new int[] {R.drawable.baseline_lock_24, R.drawable.baseline_share_24}, (itemView, id) -> {
        askBackupExport(id == R.id.btn_backupConversations);
        return true;
      });
  }

  private void askBackupExport (boolean isForConversations) {
    askPassphrase(R.string.XmppBackupNewPassword, R.string.XmppBackupNewPasswordHint, (inputView, result) -> {
      if (result.length() < MIN_PASSWORD) {
        UI.showToast(R.string.XmppPgpBackupShort, android.widget.Toast.LENGTH_SHORT);
        return false;
      }
      Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
        .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, isForConversations ? "jabberx-conversations.ceb" : "jabberx.ceb");
      openDocument(intent, Intents.ACTIVITY_RESULT_KEY_SAVE, uri -> exportBackup(uri, result, isForConversations));
      return true;
    });
  }

  private void exportBackup (Uri uri, String password, boolean isForConversations) {
    if (!startBackup()) {
      return;
    }
    UI.showToast(R.string.XmppBackupSaving, android.widget.Toast.LENGTH_LONG);
    tdlib.send(new ExportBackup(backupFile().getPath(), password, isForConversations), (result, error) -> Background.instance().post(() -> {
      if (error != null) {
        finishBackup();
        UI.showError(error);
        return;
      }
      try (InputStream in = new FileInputStream(backupFile()); OutputStream out = context.getContentResolver().openOutputStream(uri)) {
        copy(in, out);
      } catch (IOException | SecurityException e) {
        Log.e("Cannot save the copy", e);
        finishBackup();
        UI.showToast(R.string.XmppPgpNotSaved, android.widget.Toast.LENGTH_LONG);
        return;
      }
      finishBackup();
      UI.post(() -> showBackupResult(Lang.pluralBold(R.string.XmppBackupSaved, result.messages)));
    }));
  }

  // Копії за розкладом

  private BackupSchedule schedule;

  private static int periodOf (int days) {
    return days <= 0 ? R.string.XmppBackupNever : days == 1 ? R.string.XmppBackupDaily : days == 7 ? R.string.XmppBackupWeekly : R.string.XmppBackupMonthly;
  }

  private CharSequence describeSchedule () {
    if (schedule == null) {
      return Lang.getString(R.string.LoadingInformation);
    }
    String period = Lang.getString(periodOf(schedule.days));
    if (schedule.days <= 0) {
      return period;
    }
    if (!schedule.error.isEmpty()) {
      return period + " • " + Lang.getString(R.string.XmppBackupFailed);
    }
    return schedule.savedDate == 0 ? period : period + " • " + Lang.getString(R.string.XmppBackupLast, Lang.getTimestamp(schedule.savedDate, java.util.concurrent.TimeUnit.SECONDS));
  }

  private void askSchedule () {
    if (schedule == null) {
      return;
    }
    final boolean isOn = schedule.days > 0;
    final int[] days = {0, 1, 7, 30};
    final int[] ids = {R.id.btn_backupNever, R.id.btn_backupDaily, R.id.btn_backupWeekly, R.id.btn_backupMonthly};
    final IntList shown = new IntList(6), colors = new IntList(6);
    final List<String> titles = new ArrayList<>();
    for (int i = 0; i < ids.length; i++) {
      shown.append(ids[i]);
      colors.append(days[i] == schedule.days ? OptionColor.BLUE : OptionColor.NORMAL);
      titles.add(Lang.getString(periodOf(days[i])));
    }
    if (isOn) {
      shown.append(R.id.btn_backupFolder);
      colors.append(OptionColor.NORMAL);
      titles.add(Lang.getString(R.string.XmppBackupChange));
    }
    showOptions(Lang.getString(R.string.XmppBackupScheduleInfo), shown.get(), titles.toArray(new String[0]), colors.get(), null, (itemView, id) -> {
      if (id == R.id.btn_backupFolder) {
        askScheduleFolder(schedule.days);
        return true;
      }
      for (int i = 0; i < ids.length; i++) {
        if (ids[i] == id && days[i] != schedule.days) {
          if (days[i] == 0 || isOn) {
            setSchedule(days[i], "", "");
          } else {
            askScheduleFolder(days[i]);
          }
        }
      }
      return true;
    });
  }

  private void askScheduleFolder (int days) {
    askPassphrase(R.string.XmppBackupNewPassword, R.string.XmppBackupNewPasswordHint, (inputView, result) -> {
      if (result.length() < MIN_PASSWORD) {
        UI.showToast(R.string.XmppPgpBackupShort, android.widget.Toast.LENGTH_SHORT);
        return false;
      }
      final int access = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
      openDocument(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(access | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), Intents.ACTIVITY_RESULT_KEY_SAVE, uri -> {
        try {
          context.getContentResolver().takePersistableUriPermission(uri, access);
        } catch (SecurityException e) {
          Log.e("Cannot keep access to the folder", e);
          UI.showToast(R.string.AccessError, android.widget.Toast.LENGTH_SHORT);
          return;
        }
        setSchedule(days, uri.toString(), result);
      });
      return true;
    });
  }

  private void setSchedule (int days, String folder, String password) {
    tdlib.send(new SetBackupSchedule(days, folder, password), (ok, error) -> runOnUiThreadOptional(() -> {
      if (error != null) {
        UI.showError(error);
      } else {
        BackupTask.schedule(tdlib.id(), days);
        if (days > 0) {
          UI.showToast(R.string.XmppBackupSaving, android.widget.Toast.LENGTH_SHORT);
          // Перша копія робиться одразу
          UI.post(() -> {
            if (!isDestroyed()) {
              load();
            }
          }, 5000);
        }
      }
      load();
    }));
  }

  // Пароль облікового запису

  private void askNewPassword () {
    askPassphrase(R.string.XmppCurrentPassword, R.string.XmppPassword, (inputView, current) -> {
      if (current.isEmpty()) {
        return false;
      }
      UI.post(() -> askPassphrase(R.string.XmppNewPassword, R.string.XmppNewPasswordHint, (newView, password) -> {
        if (password.length() < MIN_PASSWORD) {
          UI.showToast(R.string.XmppPgpBackupShort, android.widget.Toast.LENGTH_SHORT);
          return false;
        }
        tdlib.send(new jabberx.core.ChangePassword(current, password), (result, error) -> UI.post(() -> {
          if (error != null) {
            UI.showError(error);
          } else {
            UI.showToast(R.string.XmppPasswordChanged, android.widget.Toast.LENGTH_LONG);
          }
        }));
        return true;
      }), 300);
      return true;
    });
  }

  // OpenPGP

  private interface KeyReader {
    void onKey (byte[] data);
  }

  private static final int MAX_KEY_SIZE = 1024 * 1024;

  /** Ключ беруть із буфера обміну або з файлу. */
  private void pickKey (KeyReader reader) {
    showOptions(null, new int[] {R.id.btn_pgpPaste, R.id.btn_pgpFile},
      new String[] {Lang.getString(R.string.XmppPgpPaste), Lang.getString(R.string.XmppPgpFile)}, null,
      new int[] {R.drawable.baseline_content_paste_24, R.drawable.baseline_folder_24}, (itemView, id) -> {
        if (id == R.id.btn_pgpPaste) {
          CharSequence text = U.getPasteText(context);
          if (text == null || text.toString().trim().isEmpty()) {
            UI.showToast(R.string.XmppPgpEmpty, android.widget.Toast.LENGTH_SHORT);
          } else {
            reader.onKey(text.toString().trim().getBytes(StandardCharsets.UTF_8));
          }
        } else if (id == R.id.btn_pgpFile) {
          // Файли ключів не мають усталеного типу, тож показуються всі
          Intent intent = new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
          openDocument(intent, Intents.ACTIVITY_RESULT_KEY_OPEN, uri -> {
            try (InputStream in = context.getContentResolver().openInputStream(uri)) {
              ByteArrayOutputStream out = new ByteArrayOutputStream();
              byte[] buffer = new byte[8192];
              int n;
              while (in != null && out.size() <= MAX_KEY_SIZE && (n = in.read(buffer)) != -1) {
                out.write(buffer, 0, n);
              }
              reader.onKey(out.toByteArray());
            } catch (IOException | SecurityException e) {
              Log.e("Cannot read the key file", e);
              UI.showToast(R.string.AccessError, android.widget.Toast.LENGTH_SHORT);
            }
          });
        }
        return true;
      });
  }

  private interface UriReader {
    void onUri (Uri uri);
  }

  private void openDocument (Intent intent, int requestCode, UriReader reader) {
    context().putActivityResultHandler(requestCode, (code, resultCode, data) -> {
      if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
        reader.onUri(data.getData());
      }
    });
    try {
      context().startActivityForResult(intent, requestCode);
    } catch (ActivityNotFoundException e) {
      UI.showToast(R.string.NoFilePicker, android.widget.Toast.LENGTH_SHORT);
    }
  }

  private void askPassphrase (int title, InputAlertCallback callback) {
    askPassphrase(title, title, callback);
  }

  private void askPassphrase (int title, int hint, InputAlertCallback callback) {
    MaterialEditTextGroup input = openInputAlert(Lang.getString(title), Lang.getString(hint), R.string.Done, R.string.Cancel, null, callback, true);
    // Помилку в паролі копії виявили б лише тоді, коли вона знадобиться, тому його видно
    input.getEditText().setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
  }

  private void importKey (byte[] data, String passphrase) {
    tdlib.send(new ImportPgpKey(data, passphrase), (ok, error) -> runOnUiThreadOptional(() -> {
      if (error != null && error.code == ImportPgpKey.ERROR_PASSPHRASE) {
        if (!passphrase.isEmpty()) {
          UI.showToast(R.string.XmppPgpWrongPassphrase, android.widget.Toast.LENGTH_SHORT);
        }
        askPassphrase(R.string.XmppPgpPassphrase, (inputView, result) -> {
          if (result.isEmpty()) {
            return false;
          }
          importKey(data, result);
          return true;
        });
        return;
      }
      if (error != null) {
        UI.showError(error);
      }
      load();
    }));
  }

  private void saveCopy (String passphrase) {
    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
      .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, "openpgp-private-key.asc");
    openDocument(intent, Intents.ACTIVITY_RESULT_KEY_SAVE, uri -> tdlib.send(new ExportPgpKey(passphrase), (text, error) -> runOnUiThreadOptional(() -> {
      if (error != null) {
        UI.showError(error);
        return;
      }
      try (OutputStream out = context.getContentResolver().openOutputStream(uri)) {
        if (out == null) {
          throw new IOException();
        }
        out.write(text.text.getBytes(StandardCharsets.UTF_8));
      } catch (IOException | SecurityException e) {
        Log.e("Cannot save the key", e);
        UI.showToast(R.string.XmppPgpNotSaved, android.widget.Toast.LENGTH_LONG);
        return;
      }
      UI.showToast(R.string.XmppPgpSaved, android.widget.Toast.LENGTH_SHORT);
    })));
  }

  /** true, якщо натиснуто одну з кнопок OpenPGP. */
  private boolean onPgpClick (int id) {
    if (id == R.id.btn_pgpCreate) {
      change(new CreatePgpKey());
    } else if (id == R.id.btn_pgpImport) {
      pickKey(data -> importKey(data, ""));
    } else if (id == R.id.btn_pgpAdd) {
      pickKey(data -> change(new AddPgpKey(chatId(), data)));
    } else if (id == R.id.btn_pgpSend) {
      tdlib.client().send(new SendPgpKey(chatId()), tdlib.messageHandler());
      navigateBack();
    } else if (id == R.id.btn_pgpShare) {
      tdlib.send(new ExportPgpKey(""), (text, error) -> runOnUiThreadOptional(() -> {
        if (error != null) {
          UI.showError(error);
        } else {
          Intents.shareText(text.text);
        }
      }));
    } else if (id == R.id.btn_pgpBackup) {
      askPassphrase(R.string.XmppPgpBackupHint, (inputView, result) -> {
        if (result.length() < 8) {
          UI.showToast(R.string.XmppPgpBackupShort, android.widget.Toast.LENGTH_SHORT);
          return false;
        }
        saveCopy(result);
        return true;
      });
    } else if (id == R.id.btn_pgpDelete) {
      showOptions(Lang.getString(R.string.XmppPgpDeleteInfo), new int[] {R.id.btn_pgpDelete, R.id.btn_cancel},
        new String[] {Lang.getString(R.string.XmppPgpDelete), Lang.getString(R.string.Cancel)}, new int[] {OptionColor.RED, OptionColor.NORMAL},
        new int[] {R.drawable.baseline_delete_forever_24, R.drawable.baseline_cancel_24}, (itemView, optionId) -> {
          if (optionId == R.id.btn_pgpDelete) {
            change(new DeletePgpKey());
          }
          return true;
        });
    } else {
      return false;
    }
    return true;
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
    } else if (onPgpClick(id)) {
      // Усе зроблено
    } else if (id == R.id.btn_encryptionOff || id == R.id.btn_encryptionOmemo || id == R.id.btn_encryptionPq || id == R.id.btn_encryptionPgp) {
      if (adapter.processToggle(v)) {
        change(new SetChatEncryption(chatId(), id == R.id.btn_encryptionPq ? ChatEncryption.POST_QUANTUM : id == R.id.btn_encryptionPgp ? ChatEncryption.OPENPGP : id == R.id.btn_encryptionOmemo ? ChatEncryption.OMEMO : ChatEncryption.OFF));
      }
    } else if (id == R.id.btn_avatarOpen) {
      change(new SetAvatarOpen(adapter.toggleView(v)));
    } else if (id == R.id.btn_backupImport) {
      pickBackup();
    } else if (id == R.id.btn_backupExport) {
      askBackupExport();
    } else if (id == R.id.btn_keepMessages) {
      change(new jabberx.core.SetKeepMessages(adapter.toggleView(v)));
    } else if (id == R.id.btn_keptMessages) {
      KeptMessagesController.open(this, 0, 0);
    } else if (id == R.id.btn_backupSchedule) {
      askSchedule();
    } else if (id == R.id.btn_changePassword) {
      askNewPassword();
    } else if (id == R.id.btn_signInProtection) {
      if (settings != null && settings.isProtectionLost) {
        openAlert(R.string.XmppSignIn, Lang.getString(R.string.XmppSignInLostInfo), Lang.getString(R.string.XmppSignInAllow), (dialog, which) -> {
          change(new jabberx.core.AllowUnprotectedSignIn());
          navigateBack();
        }, 0);
      }
    } else if (id == R.id.btn_showContacts) {
      change(new SetShowContacts(adapter.toggleView(v)));
    } else if (id == R.id.btn_omemoKey) {
      showKey((EncryptionKey) ((ListItem) v.getTag()).getData());
    }
  }

  /** Питає, чи довіряти новим ключам; доки відповіді немає, повідомлення чекає. */
  public static PopupLayout askAboutKeys (ViewController<?> c, long chatId, EncryptionKey[] keys, boolean isSending) {
    StringBuilder info = new StringBuilder(Lang.getString(isSending ? R.string.XmppNewKeysSending : R.string.XmppNewKeys));
    // Довгий перелік зручніше читати на екрані ключів
    for (int i = 0; i < Math.min(keys.length, 3); i++) {
      info.append("\n\n").append(keys[i].isOwn ? Lang.getString(ownKeysOf(keys[i].mode)) : keys[i].name).append('\n').append(format(keys[i]));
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
          c.tdlib().send(new SetKeyTrust(key.jid, key.device, key.mode, id == R.id.btn_keyTrust ? KeyTrust.TRUSTED : KeyTrust.DISTRUSTED), (ok, error) -> { });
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
    String info = key.jid + (isKnown ? "\n\n" + format(key) : "") + (key.isCurrent || !isKnown ? "" : "\n\n" + Lang.getString(R.string.XmppKeyHint));
    showOptions(info, ids.get(), titles.toArray(new String[0]), colors.get(), icons.get(), (itemView, id) -> {
      if (id == R.id.btn_keyVerify) {
        change(new SetKeyTrust(key.jid, key.device, key.mode, KeyTrust.VERIFIED));
      } else if (id == R.id.btn_keyTrust) {
        change(new SetKeyTrust(key.jid, key.device, key.mode, KeyTrust.TRUSTED));
      } else if (id == R.id.btn_keyDistrust) {
        change(new SetKeyTrust(key.jid, key.device, key.mode, KeyTrust.DISTRUSTED));
      } else if (id == R.id.btn_keyCopy) {
        UI.copyText(key.fingerprint, R.string.CopiedText);
      } else if (id == R.id.btn_keyRemove) {
        change(new RemoveOwnKey(key.device, key.mode));
      }
      return true;
    });
  }
}
