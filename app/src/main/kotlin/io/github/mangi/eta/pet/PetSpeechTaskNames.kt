package io.github.mangi.eta.pet

import android.content.Context
import io.github.mangi.eta.data.db.EtaDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Title-only, bounded lookup. Never reads prompt, preview, message or user profile. */
internal object PetSpeechTaskNames {
    suspend fun lookup(context: Context, target: PetTarget): String? {
        if (target.conversationId.startsWith("run:") || target.archiveSource != null) return null
        return withContext(Dispatchers.IO) {
            try {
                EtaDatabase.get(context).conversationDao().conversationShortTitle(target.conversationId)
                    ?.takeIf(String::isNotBlank)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null // The generic localized title remains valid when the DB is unavailable/new.
            }
        }
    }
}
