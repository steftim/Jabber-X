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

import org.drinkless.tdlib.TdApi;
import org.thunderdog.challegram.R;
import org.thunderdog.challegram.core.Lang;
import org.thunderdog.challegram.data.InlineResult;
import org.thunderdog.challegram.data.InlineResultCommon;
import org.thunderdog.challegram.telegram.DownloadsListUpdateListener;
import org.thunderdog.challegram.telegram.Tdlib;
import org.thunderdog.challegram.telegram.TdlibUi;
import org.thunderdog.challegram.v.CustomRecyclerView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import me.vkryl.core.StringUtils;
import tgx.td.Td;

/** Список завантажень; за екраном moeGramX (Kira Roubin, GPL-3.0). */
public class DownloadsController extends RecyclerViewController<Void> implements View.OnClickListener, View.OnLongClickListener, DownloadsListUpdateListener {
  private final Map<Integer, InlineResult<?>> results = new HashMap<>();
  private SettingsAdapter adapter;

  public DownloadsController (Context context, Tdlib tdlib) {
    super(context, tdlib);
  }

  @Override
  public int getId () {
    return R.id.controller_downloads;
  }

  @Override
  public CharSequence getName () {
    return Lang.getString(R.string.Downloads);
  }

  @Override
  protected void onCreateView (Context context, CustomRecyclerView recyclerView) {
    adapter = new SettingsAdapter(this);
    recyclerView.setAdapter(adapter);
    tdlib.listeners().subscribeToDownloadsListUpdates(this);
    load();
  }

  @Override
  public void destroy () {
    super.destroy();
    tdlib.listeners().unsubscribeFromDownloadsListUpdates(this);
  }

  // Список короткий і лежить на пристрої, тож простіше щоразу читати його весь

  @Override
  public void updateFileAddedToDownloads (TdApi.FileDownload fileDownload, TdApi.DownloadedFileCounts counts) {
    load();
  }

  @Override
  public void updateFileDownload (int fileId, int completeDate, boolean isPaused, TdApi.DownloadedFileCounts counts) {
    load();
  }

  @Override
  public void updateFileRemovedFromDownloads (int fileId, TdApi.DownloadedFileCounts counts) {
    load();
  }

  private void load () {
    tdlib.send(new TdApi.SearchFileDownloads("", false, false, "", 200), (found, error) -> {
      if (found != null) {
        runOnUiThreadOptional(() -> buildCells(found.files));
      }
    });
  }

  private void buildCells (TdApi.FileDownload[] downloads) {
    final List<ListItem> active = new ArrayList<>();
    final List<ListItem> completed = new ArrayList<>();
    for (TdApi.FileDownload download : downloads) {
      InlineResult<?> result = results.get(download.fileId);
      if (result == null) {
        result = newResult(download.message);
        if (result == null) {
          continue;
        }
        results.put(download.fileId, result);
      }
      (download.completeDate != 0 ? completed : active).add(new ListItem(ListItem.TYPE_CUSTOM_INLINE, R.id.btn_file).setLongId(download.fileId).setData(result));
    }
    final List<ListItem> items = new ArrayList<>();
    if (active.isEmpty() && completed.isEmpty()) {
      items.add(new ListItem(ListItem.TYPE_EMPTY, 0, 0, R.string.NoDownloads));
    } else {
      items.add(new ListItem(ListItem.TYPE_EMPTY_OFFSET_SMALL));
      addSection(items, active, R.string.DownloadsActive);
      addSection(items, completed, R.string.DownloadsCompleted);
      items.add(new ListItem(ListItem.TYPE_SHADOW_TOP));
      items.add(new ListItem(ListItem.TYPE_SETTING, R.id.btn_clearDownloads, R.drawable.baseline_clear_all_24, R.string.ClearDownloads));
      items.add(new ListItem(ListItem.TYPE_SHADOW_BOTTOM));
      items.add(new ListItem(ListItem.TYPE_DESCRIPTION, 0, 0, R.string.ClearDownloadsHint));
    }
    adapter.replaceItems(items);
  }

  private static void addSection (List<ListItem> items, List<ListItem> files, int titleRes) {
    if (!files.isEmpty()) {
      items.add(new ListItem(ListItem.TYPE_HEADER, 0, 0, titleRes));
      items.add(new ListItem(ListItem.TYPE_SHADOW_TOP));
      items.addAll(files);
      items.add(new ListItem(ListItem.TYPE_SHADOW_BOTTOM));
    }
  }

  private InlineResult<?> newResult (TdApi.Message message) {
    if (message.content.getConstructor() == TdApi.MessageVideo.CONSTRUCTOR) {
      // Відео показуємо рядком, як і решту файлів
      final TdApi.Video video = ((TdApi.MessageVideo) message.content).video;
      final String name = StringUtils.isEmpty(video.fileName) ? Lang.getString(R.string.Video) : video.fileName;
      return new InlineResultCommon(context, tdlib, message, new TdApi.Document(name, video.mimeType, video.minithumbnail, video.thumbnail, video.video)).setMessage(message);
    }
    final InlineResult<?> result = InlineResult.valueOf(context, tdlib, message);
    if (result instanceof InlineResultCommon && Td.isAudio(message.content)) {
      ((InlineResultCommon) result).setIsTrack(false);
    }
    return result;
  }

  @Override
  public void onClick (View v) {
    final int viewId = v.getId();
    if (viewId == R.id.btn_clearDownloads) {
      // Ті, що ще завантажуються, довелося б спинити, тож прибираємо лише готові
      tdlib.client().send(new TdApi.RemoveAllFilesFromDownloads(false, true, false), tdlib.okHandler());
    } else if (viewId == R.id.btn_file) {
      final InlineResult<?> result = (InlineResult<?>) ((ListItem) v.getTag()).getData();
      if (result.getType() == InlineResult.TYPE_AUDIO) {
        tdlib.context().player().playPauseMessage(tdlib, result.getMessage(), null);
      } else {
        ((InlineResultCommon) result).performClick(v);
      }
    }
  }

  @Override
  public boolean onLongClick (View v) {
    if (v.getId() != R.id.btn_file) {
      return false;
    }
    final ListItem item = (ListItem) v.getTag();
    final int fileId = (int) item.getLongId();
    final TdApi.Message message = ((InlineResult<?>) item.getData()).getMessage();
    showOptions(null,
      new int[] {R.id.btn_showInChat, R.id.btn_removeFromDownloads, R.id.btn_deleteFile},
      new String[] {Lang.getString(R.string.ShowInChat), Lang.getString(R.string.RemoveFromDownloads), Lang.getString(R.string.DeleteFromCache)},
      new int[] {OptionColor.NORMAL, OptionColor.NORMAL, OptionColor.RED},
      new int[] {R.drawable.baseline_visibility_24, R.drawable.baseline_remove_circle_24, R.drawable.baseline_delete_24},
      (itemView, id) -> {
        if (id == R.id.btn_showInChat) {
          tdlib.ui().openMessage(this, message, new TdlibUi.UrlOpenParameters());
        } else if (id == R.id.btn_removeFromDownloads || id == R.id.btn_deleteFile) {
          if (id == R.id.btn_deleteFile) {
            tdlib.context().player().stopPlaybackIfPlaying(fileId);
          }
          tdlib.client().send(new TdApi.RemoveFileFromDownloads(fileId, id == R.id.btn_deleteFile), tdlib.okHandler());
        }
        return true;
      });
    return true;
  }
}
