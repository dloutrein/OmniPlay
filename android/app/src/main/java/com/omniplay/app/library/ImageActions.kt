package com.omniplay.app.library

import android.app.RecoverableSecurityException
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.omniplay.app.model.MediaItem
import com.omniplay.app.model.MediaSourceType
import com.omniplay.app.model.NetworkShare
import com.omniplay.app.network.SmbContextFactory
import jcifs.smb.SmbFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Share / Delete for a library file (the picture viewer's buttons). */
object ImageActions {
    sealed interface DeleteResult {
        data object Done : DeleteResult
        /** Android asks the user itself first (a file in the device's gallery). */
        data class NeedsConfirmation(val sender: IntentSender) : DeleteResult
        data class Failed(val message: String) : DeleteResult
    }

    /** A "Share" chooser for [item]. A file on a share is copied to this device first. */
    suspend fun shareIntent(context: Context, item: MediaItem, share: NetworkShare?): Intent = withContext(Dispatchers.IO) {
        val uri = if (item.sourceType == MediaSourceType.NETWORK) {
            share ?: error("The network share for this file is no longer configured.")
            val dir = File(context.cacheDir, "shared").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val file = File(dir, item.name.replace(Regex("[/\\\\]"), "_"))
            val url = SmbContextFactory.urlFor(share, item.path.removePrefix("smb://${share.id}/"))
            SmbFile(url, SmbContextFactory.contextFor(share)).openInputStream().use { input -> file.outputStream().use { input.copyTo(it) } }
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } else {
            Uri.parse(item.path)
        }
        val mime = context.contentResolver.getType(uri) ?: "image/*"
        val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        Intent.createChooser(send, item.name).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** Deletes [item]'s file from its folder or share. */
    suspend fun delete(context: Context, item: MediaItem, share: NetworkShare?): DeleteResult = withContext(Dispatchers.IO) {
        try {
            if (item.sourceType == MediaSourceType.NETWORK) {
                share ?: return@withContext DeleteResult.Failed("The network share for this file is no longer configured.")
                val url = SmbContextFactory.urlFor(share, item.path.removePrefix("smb://${share.id}/"))
                SmbFile(url, SmbContextFactory.contextFor(share)).delete()
                return@withContext DeleteResult.Done
            }
            val uri = Uri.parse(item.path)
            if (uri.authority == MediaStore.AUTHORITY) {
                // A gallery file this app didn't create: Android shows its own "Allow deletion?".
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    return@withContext DeleteResult.NeedsConfirmation(
                        MediaStore.createDeleteRequest(context.contentResolver, listOf(uri)).intentSender
                    )
                }
                return@withContext try {
                    if (context.contentResolver.delete(uri, null, null) > 0) DeleteResult.Done
                    else DeleteResult.Failed("Couldn't delete ${item.name}.")
                } catch (e: SecurityException) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && e is RecoverableSecurityException) {
                        DeleteResult.NeedsConfirmation(e.userAction.actionIntent.intentSender)
                    } else {
                        DeleteResult.Failed("Android didn't allow deleting ${item.name}.")
                    }
                }
            }
            if (DocumentsContract.deleteDocument(context.contentResolver, uri)) DeleteResult.Done
            else DeleteResult.Failed("Couldn't delete ${item.name}.")
        } catch (e: Exception) {
            DeleteResult.Failed("Couldn't delete ${item.name}: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}
