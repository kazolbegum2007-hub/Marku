package org.appdevforall.codeonthego.actions.main

import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import com.byteloomlabs.makru.agent.ui.MakruAgentActivity
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.ActionItem
import org.appdevforall.codeonthego.actions.markInvisible

/**
 * Makru (ByteLoom Labs) step 2: main-screen entry to the AI agent.
 * Opens the agent screen (project picker, provider settings, chat).
 */
class AgentAction(
	context: Context,
) : ActionItem {
	override val id: String = ID

	companion object {
		const val ID = "makru.main.aiAgent"
	}

	override var label: String = "Makru AI Agent"
	override var visible: Boolean = true
	override var enabled: Boolean = true
	override var icon: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_ai)
	override var requiresUIThread: Boolean = true
	override var location: ActionItem.Location = ActionItem.Location.MAIN_SCREEN
	// Orders 0-7 are taken on the main screen (Donate=6, Docs=7).
	override val order: Int = 8

	override fun prepare(data: ActionData) {
		super.prepare(data)
		if (data.get(Context::class.java) == null) {
			markInvisible()
		}
	}

	override suspend fun execAction(data: ActionData): Any {
		val context = data.get(Context::class.java) ?: return false
		context.startActivity(Intent(context, MakruAgentActivity::class.java))
		return true
	}
}
