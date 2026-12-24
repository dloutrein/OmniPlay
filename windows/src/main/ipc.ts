import { app, BrowserWindow, clipboard, ClipboardItem, dialog, ipcMain, nativeImage, shell } from "electron";
import { readFile } from "node:fs/promises";
import { IPC } from "../shared/ipc.js";
import { episodeOf, sameEpisode, searchKey } from "../shared/episodes.js";
import type { FetchSources, LocalFolder, MediaItem, NetworkShare, SiteProfile } from "../shared/types.js";
import {
  addLocalFolder,
  addNetworkShare,
  addSiteProfile,
  getSettings,
  removeLocalFolder,
  removeNetworkShare,
  removeSiteProfile,
  updateLocalFolder,
  updateNetworkShare,
  updateSiteProfile,
  updateTmdbApiKey,
  updateTorrentDownloadFolder, setFolderExcluded, setShowExcludedFolders } from "./settings.js";
import { libraryScanStatus, scanLibrary, withConfirmation } from "./library/libraryScan.js";
import { relPathFromMediaPath, testShareConnection } from "./network/smbClient.js";
import { closeRawFile, downloadRawFile, openRawFile, readRawRange, toSmbPath } from "./network/smbRawClient.js";
import { connectShare, smbDelete } from "./transfer/smbWrite.js";
import { ensureStreamServer, registerLocalStream, registerStream, unregisterStream } from "./network/streamServer.js";
import { searchSites } from "./search/siteSearch.js";
import { clearLog, log, logPath } from "./log.js";
import { getResume, listResume, saveResume } from "./resume.js";
import { handOffDownload } from "./torrent/handoff.js";
import { registerCopyHandlers } from "./transfer/copyIpc.js";
import { registerRemoteHandlers } from "./remote/remoteIpc.js";
import { registerCastHandlers } from "./cast/castIpc.js";
import { registerTvHandlers } from "./tv/tvIpc.js";
import { registerTorrentHandlers } from "./torrent/torrentIpc.js";
import { applyManualEdit, applyMetadata, clearMetadata, getAllItems, pruneItems, setTitleForFetch, titleIsManual } from "./db.js";
import { readSidecar, scanMetadataForLibrary, writeSidecar } from "./metadata/metadataScanner.js";
import { searchCandidates } from "./metadata/fetchCandidates.js";
import { findSubtitles } from "./subtitles/subtitleFinder.js";
import { startEmbeddedSubtitles, stopEmbeddedSubtitles } from "./subtitles/embeddedSubtitles.js";

export function registerIpcHandlers(): void {
  ipcMain.handle(IPC.settingsGet, () => getSettings());
  ipcMain.handle(IPC.settingsUpdateTmdbApiKey, (_e, tmdbApiKey: string) => updateTmdbApiKey(tmdbApiKey));
  ipcMain.handle(IPC.settingsUpdateTorrentDownloadFolder, (_e, folder: string) => updateTorrentDownloadFolder(folder));
  registerTorrentHandlers();
  registerCopyHandlers();
  registerRemoteHandlers();
  registerCastHandlers();
  registerTvHandlers();

  ipcMain.handle(IPC.folderPick, async () => {
    const result = await dialog.showOpenDialog({ properties: ["openDirectory"] });
    if (result.canceled || result.filePaths.length === 0) return null;
    return result.filePaths[0];
  });

  ipcMain.handle(IPC.folderAdd, (_e, folderPath: string, label: string) => addLocalFolder(folderPath, label));
  ipcMain.handle(IPC.folderUpdate, (_e, folder: LocalFolder) => updateLocalFolder(folder));
  ipcMain.handle(IPC.folderRemove, (_e, id: string) => removeLocalFolder(id));

  ipcMain.handle(IPC.shareAdd, (_e, share: Omit<NetworkShare, "id">) => addNetworkShare(share));
  ipcMain.handle(IPC.shareUpdate, (_e, share: NetworkShare) => updateNetworkShare(share));
  ipcMain.handle(IPC.shareRemove, (_e, id: string) => removeNetworkShare(id));
  ipcMain.handle(IPC.shareTest, (_e, share: NetworkShare) => testShareConnection(share));

  ipcMain.handle(IPC.siteProfileAdd, (_e, profile: Omit<SiteProfile, "id">) => addSiteProfile(profile));
  ipcMain.handle(IPC.siteProfileUpdate, (_e, profile: SiteProfile) => updateSiteProfile(profile));
  ipcMain.handle(IPC.siteProfileRemove, (_e, id: string) => removeSiteProfile(id));

  // Settings' Scan buttons: the same background scan the app runs at startup (joined if it's
  // already running); the Library fills in as it goes. Resolves once every folder/share is done.
  ipcMain.handle(IPC.libraryScan, async () => {
    const { errors } = await scanLibrary("local", true);
    if (errors.length > 0) throw new Error(errors.join(" "));
    return getAllItems();
  });
  ipcMain.handle(IPC.libraryGetScanStatus, () => libraryScanStatus());
  ipcMain.handle(IPC.appVersion, () => app.getVersion());
  ipcMain.handle(IPC.appClearLog, () => clearLog());
  ipcMain.handle(IPC.resumeGet, (_e, itemId: string) => getResume(itemId));
  ipcMain.handle(IPC.resumeList, () => listResume());
  ipcMain.handle(IPC.folderSetExcluded, (_e, key: string, excluded: boolean) => {
    setFolderExcluded(key, excluded);
    // Rescan that kind of source in the background: an excluded folder's files drop out, an
    // included one's come back.
    void scanLibrary(key.startsWith("network:") ? "network" : "local").catch(() => {});
  });
  ipcMain.handle(IPC.folderSetShowExcluded, (_e, show: boolean) => setShowExcludedFolders(show));
  ipcMain.handle(IPC.resumeSave, (_e, itemId: string, positionMs: number, durationMs: number, ended: boolean) =>
    saveResume(itemId, positionMs, durationMs, ended)
  );
  ipcMain.handle(IPC.appOpenLog, async () => {
    log("app", `opened the log (version ${app.getVersion()})`);
    const error = await shell.openPath(logPath());
    if (error) throw new Error(error);
    return logPath();
  });

  ipcMain.handle(IPC.libraryGetItems, async () => withConfirmation(await getAllItems()));

  // Tracks the single in-flight scan's AbortController so a Cancel click (a separate, fire-and-
  // forget channel — see IPC.metadataScanCancel) can reach it. The UI only lets one scan run at a
  // time (the Fetch button disables itself while running), so one slot is enough.
  let currentScanAbort: AbortController | null = null;

  ipcMain.handle(IPC.metadataScan, async (e, itemIds?: string[], force?: boolean, searchAs?: { title?: string; year?: string; season?: number | null; episode?: number | null }, sources?: FetchSources) => {
    // Fetch from an item's edit window: look it up by what's typed there (nothing typed: by the
    // file name), not by the title it had — a wrong title would just find the same wrong match.
    // A typed title counts as typed by hand, so the fetch keeps it.
    if (searchAs && itemIds) for (const id of itemIds) await setTitleForFetch(id, searchAs.title, searchAs.season, searchAs.episode);
    const allItems = await getAllItems();
    let items = itemIds ? allItems.filter((i) => itemIds.includes(i.id)) : allItems;
    if (searchAs) items = items.map((i) => ({ ...i, year: searchAs.year?.trim() || undefined }));
    const { networkShares, tmdbApiKey } = getSettings();
    const controller = new AbortController();
    currentScanAbort = controller;
    try {
      const found = await scanMetadataForLibrary(items, networkShares, force, {
        signal: controller.signal,
        onProgress: (event) => e.sender.send(IPC.metadataScanProgress, event),
        sources,
        tmdbApiKey
      });
      const updated = await applyMetadata(found, force);
      // Fetching now runs from Settings, so tell the Library to pick up the new artwork.
      for (const win of BrowserWindow.getAllWindows()) win.webContents.send(IPC.libraryChanged);
      return updated;
    } finally {
      if (currentScanAbort === controller) currentScanAbort = null;
    }
  });

  // Fetch from edit info: every search's results, for the user to pick from (nothing is saved).
  ipcMain.handle(
    IPC.metadataSearch,
    async (_e, itemId: string, typed: { title?: string; year?: string; season?: number | null; episode?: number | null }, sources: FetchSources) => {
      const item = (await getAllItems()).find((i) => i.id === itemId);
      if (!item) throw new Error("This file is no longer in the library.");
      const { networkShares, tmdbApiKey } = getSettings();
      return searchCandidates(item, typed, sources, networkShares, tmdbApiKey);
    }
  );

  ipcMain.on(IPC.metadataScanCancel, () => {
    currentScanAbort?.abort();
  });

  ipcMain.handle(
    IPC.itemUpdateMetadata,
    async (_e, itemId: string, edits: { title?: string; year?: string; tags?: string[]; artworkUrl?: string; season?: number | null; episode?: number | null }) => {
      const items = await getAllItems();
      const item = items.find((i) => i.id === itemId);
      if (!item) throw new Error("Item not found — try rescanning.");

      const { networkShares } = getSettings();
      const existingSidecar = (await readSidecar(item, networkShares).catch(() => null)) ?? {};
      // Made another episode: its old name no longer applies.
      const nextEpisode =
        edits.season !== undefined || edits.episode !== undefined
          ? edits.season != null && edits.episode != null
            ? { season: edits.season, episode: edits.episode }
            : { season: undefined, episode: undefined }
          : {};
      const keepEpisodeTitle = sameEpisode(item, { ...item, ...nextEpisode });
      const edited = { ...item, ...nextEpisode, ...(edits.title !== undefined ? { title: edits.title || undefined } : {}) };
      const keepShowInfo = keepEpisodeTitle && searchKey(episodeOf(item)?.show ?? "") === searchKey(episodeOf(edited)?.show ?? "");
      const mergedSidecar = {
        ...existingSidecar,
        title: edits.title !== undefined ? edits.title || undefined : existingSidecar.title,
        year: edits.year !== undefined ? edits.year || undefined : existingSidecar.year,
        tags: edits.tags !== undefined ? edits.tags : existingSidecar.tags,
        artworkUrl: edits.artworkUrl !== undefined ? edits.artworkUrl || undefined : existingSidecar.artworkUrl,
        infoFetched: true,
        titleEdited: edits.title !== undefined ? titleIsManual(edits.title, item) : existingSidecar.titleEdited,
        season: edits.season !== undefined ? edits.season ?? undefined : existingSidecar.season,
        episode: edits.episode !== undefined ? edits.episode ?? undefined : existingSidecar.episode,
        episodeTitle: keepEpisodeTitle ? existingSidecar.episodeTitle ?? item.episodeTitle : undefined,
        // The descriptions are of the episode and show it was: gone once it's another one.
        ...(keepShowInfo ? {} : { overview: undefined, stillUrl: undefined, show: undefined })
      };
      await writeSidecar(item, mergedSidecar, networkShares).catch(() => {
        // Best-effort: a read-only share or a transient SMB error shouldn't block the edit from
        // applying to this device's own database below.
      });

      return applyManualEdit(itemId, edits);
    }
  );

  ipcMain.handle(IPC.itemClearMetadata, async (_e, itemId: string) => {
    const items = await getAllItems();
    const item = items.find((i) => i.id === itemId);
    if (!item) throw new Error("Item not found — try rescanning.");

    const { networkShares } = getSettings();
    await writeSidecar(item, {}, networkShares).catch(() => {
      // Best-effort, same as every other sidecar write — a read-only share or a transient SMB
      // error shouldn't block the item's own database entry from being cleared below.
    });

    return clearMetadata(itemId);
  });

  ipcMain.handle(IPC.pickImageFile, async () => {
    const result = await dialog.showOpenDialog({
      properties: ["openFile"],
      filters: [{ name: "Images", extensions: ["png", "jpg", "jpeg", "gif", "webp", "bmp"] }]
    });
    if (result.canceled || result.filePaths.length === 0) return null;
    const filePath = result.filePaths[0];
    const ext = filePath.split(".").pop()?.toLowerCase() ?? "png";
    const mime = ext === "jpg" ? "jpeg" : ext;
    const buffer = await readFile(filePath);
    return `data:image/${mime};base64,${buffer.toString("base64")}`;
  });

  ipcMain.handle(IPC.libraryOpenItem, async (_e, item: MediaItem) => {
    if (item.source.type !== "local") {
      throw new Error("Network items are streamed, not opened directly — use openNetworkStream.");
    }
    const openError = await shell.openPath(item.path);
    if (openError) throw new Error(openError);
  });

  ipcMain.handle(IPC.libraryDeleteItem, async (_e, item: MediaItem) => {
    if (item.source.type === "local") {
      await shell.trashItem(item.path);
    } else {
      const shareId = item.source.shareId;
      const share = getSettings().networkShares.find((s) => s.id === shareId);
      if (!share) throw new Error("The network share for this file is no longer configured.");
      const client = connectShare(share);
      try {
        await smbDelete(client, toSmbPath(relPathFromMediaPath(share, item.path)));
      } finally {
        client.close();
      }
    }
    log("library", `deleted ${item.path}`);
    await pruneItems((i) => i.id === item.id);
    for (const win of BrowserWindow.getAllWindows()) win.webContents.send(IPC.libraryChanged);
  });

  ipcMain.handle(IPC.libraryCopyImage, async (_e, item: MediaItem) => {
    let image: Electron.NativeImage;
    if (item.source.type === "local") {
      image = nativeImage.createFromPath(item.path);
    } else {
      const shareId = item.source.shareId;
      const share = getSettings().networkShares.find((s) => s.id === shareId);
      if (!share) throw new Error("The network share for this file is no longer configured.");
      const handle = await openRawFile(share, relPathFromMediaPath(share, item.path));
      try {
        image = nativeImage.createFromBuffer(await readRawRange(handle, 0, handle.size));
      } finally {
        await closeRawFile(handle);
      }
    }
    if (image.isEmpty()) throw new Error("This picture's format can't be copied (try a JPEG or PNG).");
    // Electron 45's clipboard takes W3C-style items: the picture as PNG.
    await clipboard.write([new ClipboardItem({ "image/png": new Blob([new Uint8Array(image.toPNG())], { type: "image/png" }) })]);
  });

  ipcMain.handle(IPC.networkScan, async () => {
    const { errors } = await scanLibrary("network", true);
    if (errors.length > 0) throw new Error(errors.join(" "));
    return getAllItems();
  });

  ipcMain.handle(IPC.networkStreamOpen, async (_e, item: MediaItem) => {
    const source = item.source;
    if (source.type === "local") {
      // Played in the app's own player too, so the position can be remembered.
      const port = await ensureStreamServer();
      const token = registerLocalStream(item.path, item.extension);
      return { url: `http://127.0.0.1:${port}/stream/${token}`, token };
    }
    const { networkShares } = getSettings();
    const share = networkShares.find((s) => s.id === source.shareId);
    if (!share) throw new Error("Network share for this item is no longer configured.");
    const relPath = relPathFromMediaPath(share, item.path);
    const port = await ensureStreamServer();
    const token = registerStream(share, relPath, item.extension);
    return { url: `http://127.0.0.1:${port}/stream/${token}`, token };
  });

  ipcMain.handle(IPC.networkStreamClose, (_e, token: string) => {
    unregisterStream(token);
  });

  ipcMain.handle(IPC.subtitlesFind, (_e, item: MediaItem) => findSubtitles(item));
  ipcMain.handle(IPC.subtitlesEmbedded, (e, item: MediaItem) => startEmbeddedSubtitles(item, e.sender));
  ipcMain.on(IPC.subtitlesEmbeddedStop, (e, key: string) => stopEmbeddedSubtitles(key, e.sender));

  ipcMain.handle(IPC.networkDownload, async (e, item: MediaItem) => {
    const source = item.source;
    if (source.type !== "network") throw new Error("Not a network item.");
    const { networkShares } = getSettings();
    const share = networkShares.find((s) => s.id === source.shareId);
    if (!share) throw new Error("Network share for this item is no longer configured.");

    const result = await dialog.showSaveDialog({ defaultPath: item.name });
    if (result.canceled || !result.filePath) return null;

    const relPath = relPathFromMediaPath(share, item.path);
    await downloadRawFile(share, relPath, result.filePath, (bytesWritten, totalBytes) => {
      e.sender.send(IPC.networkDownloadProgress, { bytesWritten, totalBytes });
    });
    return result.filePath;
  });

  ipcMain.handle(IPC.searchRun, async (_e, query: string, profileIds?: string[]) => {
    const { siteProfiles } = getSettings();
    const profiles = profileIds?.length
      ? siteProfiles.filter((p) => profileIds.includes(p.id))
      : siteProfiles;
    return searchSites(profiles, query);
  });

  ipcMain.handle(IPC.torrentDownload, (_e, url: string) => handOffDownload(url));
}
