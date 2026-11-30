package io.github.mangi.eta.pet

import android.content.Context
import android.content.Intent
import io.github.mangi.eta.ui.MainActivity

internal object PetActions {
    const val OPEN_SETTINGS = "io.github.mangi.eta.OPEN_PET_SETTINGS"
    fun settings(context: Context) = launch(context, Intent(context, MainActivity::class.java).setAction(OPEN_SETTINGS))
    fun open(context: Context, target: PetTarget?) {
        val intent = Intent(context, MainActivity::class.java)
        when {
            target?.archiveSource != null && target.archiveKey != null -> intent
                .setAction(MainActivity.ACTION_OPEN_ARCHIVED_CONVERSATION)
                .putExtra(MainActivity.EXTRA_HANDOFF_SOURCE, target.archiveSource)
                .putExtra(MainActivity.EXTRA_CONVERSATION_KEY, target.archiveKey)
            target != null && !target.conversationId.startsWith("run:") -> intent
                .setAction(MainActivity.ACTION_OPEN_CONVERSATION_ID)
                .putExtra(MainActivity.EXTRA_CONVERSATION_ID, target.conversationId)
        }
        PetRuntime.dismissNotice()
        launch(context, intent)
    }
    fun launch(context: Context, intent: Intent) {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP))
    }
}
