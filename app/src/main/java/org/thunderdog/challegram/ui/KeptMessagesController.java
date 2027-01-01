/*
 * This file is a part of JabberX
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package org.thunderdog.challegram.ui;

import android.content.Context;
import android.view.View;

import org.thunderdog.challegram.R;
import org.thunderdog.challegram.U;
import org.thunderdog.challegram.core.Lang;
import org.thunderdog.challegram.navigation.ViewController;
import org.thunderdog.challegram.telegram.Tdlib;
import org.thunderdog.challegram.tool.UI;
import org.thunderdog.challegram.v.CustomRecyclerView;
import org.thunderdog.challegram.component.base.SettingView;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import jabberx.core.ForgetKeptMessages;
import jabberx.core.GetKeptMessages;
import jabberx.core.KeptMessage;

/** Збережені на пристрої копії повідомлень, які співрозмовники видалили або виправили. */
public class KeptMessagesController extends RecyclerViewController<KeptMessagesController.Args> implements View.OnClickListener {
  public static class Args {
    public final long chatId, messageId;

    /** 0: усі чати, усі повідомлення. */
    public Args (long chatId, long messageId) {
      this.chatId = chatId;
      this.messageId = messageId;
    }
  }

  private SettingsAdapter adapter;

  public KeptMessagesController (Context context, Tdlib tdlib) {
    super(context, tdlib);
  }

  public static void open (ViewController<?> from, long chatId, long messageId) {
    KeptMessagesController c = new KeptMessagesController(from.context(), from.tdlib());
    c.setArguments(new Args(chatId, messageId));
    from.navigateTo(c);
  }

  @Override
  public int getId () {
    return R.id.controller_keptMessages;
  }

  @Override
  public CharSequence getName () {
    return Lang.getString(getArgumentsStrict().messageId != 0 ? R.string.KeptVersions : R.string.KeptMessages);
  }

  @Override
  protected void onCreateView (Context context, CustomRecyclerView recyclerView) {
    adapter = new SettingsAdapter(this) {
      @Override
      protected void setValuedSetting (ListItem item, SettingView view, boolean isUpdate) {
        KeptMessage m = (KeptMessage) item.getData();
        if (m != null) {
          view.setData(m.text);
        }
      }
    };
    recyclerView.setAdapter(adapter);
    load();
  }

  private void load () {
    tdlib.send(new GetKeptMessages(getArgumentsStrict().chatId, getArgumentsStrict().messageId), (result, error) -> runOnUiThreadOptional(() -> {
      if (error != null) {
        UI.showError(error);
        return;
      }
      List<ListItem> items = new ArrayList<>();
      if (result.messages.length == 0) {
        items.add(new ListItem(ListItem.TYPE_EMPTY, 0, 0, R.string.KeptNone));
        adapter.setItems(items, false);
        return;
      }
      items.add(new ListItem(ListItem.TYPE_EMPTY_OFFSET_SMALL));
      items.add(new ListItem(ListItem.TYPE_SHADOW_TOP));
      boolean isFirst = true;
      for (KeptMessage m : result.messages) {
        if (!isFirst) {
          items.add(new ListItem(ListItem.TYPE_SEPARATOR_FULL));
        }
        isFirst = false;
        String title = (getArgumentsStrict().chatId == 0 && !m.chat.equals(m.sender) ? m.chat + " • " : "") + m.sender + " • " +
          Lang.getString(m.isDeleted ? R.string.KeptDeleted : R.string.KeptEdited, Lang.getTimestamp(m.changeDate, TimeUnit.SECONDS));
        items.add(new ListItem(ListItem.TYPE_INFO_MULTILINE, R.id.btn_keptMessage, m.isDeleted ? R.drawable.baseline_delete_24 : R.drawable.baseline_edit_24, title, false).setData(m));
      }
      items.add(new ListItem(ListItem.TYPE_SHADOW_BOTTOM));
      adapter.setItems(items, false);
    }));
  }

  @Override
  public void onClick (View v) {
    if (v.getId() != R.id.btn_keptMessage) {
      return;
    }
    final KeptMessage m = (KeptMessage) ((ListItem) v.getTag()).getData();
    final boolean hasFile = !m.path.isEmpty() && new File(m.path).exists();
    final boolean hasMessage = !m.isDeleted && getArgumentsStrict().messageId == 0;
    final int[] ids = new int[2 + (hasMessage ? 1 : 0)], colors = new int[ids.length], icons = new int[ids.length];
    final String[] titles = new String[ids.length];
    int i = 0;
    ids[i] = hasFile ? R.id.btn_openIn : R.id.btn_messageCopy;
    icons[i] = hasFile ? R.drawable.baseline_open_in_browser_24 : R.drawable.baseline_content_copy_24;
    titles[i++] = Lang.getString(hasFile ? R.string.Open : R.string.Copy);
    if (hasMessage) {
      ids[i] = R.id.btn_showInChat;
      icons[i] = R.drawable.baseline_visibility_24;
      titles[i++] = Lang.getString(R.string.ShowInChat);
    }
    ids[i] = R.id.btn_delete;
    icons[i] = R.drawable.baseline_delete_24;
    titles[i] = Lang.getString(R.string.Delete);
    java.util.Arrays.fill(colors, OptionColor.NORMAL);
    colors[i] = OptionColor.RED;
    // У списку довгий текст обрізано
    showOptions(hasFile ? null : m.text.length() > 2000 ? m.text.substring(0, 2000) + "…" : m.text, ids, titles, colors, icons, (itemView, id) -> {
      if (id == R.id.btn_openIn) {
        U.openFile(this, m.text, new File(m.path), m.mime, 0);
      } else if (id == R.id.btn_messageCopy) {
        UI.copyText(m.text, R.string.CopiedText);
      } else if (id == R.id.btn_showInChat) {
        tdlib.ui().openMessage(this, m.chatId, new tgx.td.MessageId(m.chatId, m.messageId), null);
      } else if (id == R.id.btn_delete) {
        tdlib.send(new ForgetKeptMessages(m.id), (ok, error) -> runOnUiThreadOptional(this::load));
      }
      return true;
    });
  }
}
