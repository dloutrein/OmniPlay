package com.omniplay.app.di

import android.content.Context
import com.omniplay.app.artwork.ArtworkFetcher
import com.omniplay.app.data.ItemCacheRepository
import com.omniplay.app.data.SettingsRepository
import com.omniplay.app.library.LocalFolderScanner
import com.omniplay.app.library.MediaStoreScanner
import com.omniplay.app.network.SmbShareBrowser
import com.omniplay.app.search.HeadlessWebViewFetcher
import com.omniplay.app.search.SiteSearchRepository
import com.omniplay.app.torrent.TorrentHandoff
import com.omniplay.app.transfer.TransferManager
import com.omniplay.app.transfer.TransferStorage

/** Manual singleton wiring (no DI framework). */
object ServiceLocator {
    private lateinit var appContext: Context

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** The application context (for things like the image loader). */
    val context: Context get() = appContext

    val settingsRepository: SettingsRepository by lazy { SettingsRepository(appContext) }
    val itemCacheRepository: ItemCacheRepository by lazy { ItemCacheRepository(appContext) }
    val mediaStoreScanner: MediaStoreScanner by lazy { MediaStoreScanner(appContext) }
    val localFolderScanner: LocalFolderScanner by lazy { LocalFolderScanner(appContext) }
    val smbShareBrowser: SmbShareBrowser by lazy { SmbShareBrowser(appContext.filesDir) }
    val headlessWebViewFetcher: HeadlessWebViewFetcher by lazy { HeadlessWebViewFetcher(appContext) }
    val siteSearchRepository: SiteSearchRepository by lazy { SiteSearchRepository(headlessWebViewFetcher) }
    val torrentHandoff: TorrentHandoff by lazy { TorrentHandoff(appContext) }
    val artworkFetcher: ArtworkFetcher by lazy { ArtworkFetcher(appContext, showInfo) }
    val showInfo: com.omniplay.app.artwork.ShowInfoStore by lazy { com.omniplay.app.artwork.ShowInfoStore(appContext) }
    val transferStorage: TransferStorage by lazy { TransferStorage(appContext) }
    val transferManager: TransferManager by lazy { TransferManager(appContext, settingsRepository, transferStorage) }
    val castManager: com.omniplay.app.cast.CastManager by lazy {
        com.omniplay.app.cast.CastManager(appContext, settingsRepository)
    }
    val tvGuide: com.omniplay.app.tv.TvGuideController by lazy { com.omniplay.app.tv.TvGuideController(appContext) }
    val audioLibrary: com.omniplay.app.audio.AudioLibrary by lazy { com.omniplay.app.audio.AudioLibrary(appContext) }
    val audioPlayer: com.omniplay.app.audio.AudioPlayer by lazy { com.omniplay.app.audio.AudioPlayer(appContext, audioLibrary) }
    val remoteManager: com.omniplay.app.remote.RemoteManager by lazy {
        com.omniplay.app.remote.RemoteManager(appContext, settingsRepository, transferManager)
    }
}
