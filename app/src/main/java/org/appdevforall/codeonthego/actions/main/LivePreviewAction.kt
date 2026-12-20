package org.appdevforall.codeonthego.actions.main

import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import com.byteloomlabs.makru.preview.MakruPreviewActivity
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.ActionItem
import org.appdevforall.codeonthego.actions.markInvisible

/**
 * Makru (ByteLoom Labs) step 1: main-screen entry to the live preview.
 * Opens the sample guest app inside a virtual phone frame.
 */
class LivePreviewAction(
	context: Context,
) : ActionItem {
	override val id: String = ID

	companion object {
		const val ID = "makru.main.livePreview"
	}

	override var label: String = "Makru Live Preview"
	override var visible: Boolean = true
	override var enabled: Boolean = true
	override var icon: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_ai)
	override var requiresUIThread: Boolean = true
	override var location: ActionItem.Location = ActionItem.Location.MAIN_SCREEN
	override val order: Int = 5

	override fun prepare(data: ActionData) {
		super.prepare(data)
		if (data.get(Context::class.java) == null) {
			markInvisible()
		}
	}

	override suspend fun execAction(data: ActionData): Any {
		val context = data.get(Context::class.java) ?: return false
		context.startActivity(Intent(context, MakruPreviewActivity::class.java))
		return true
	}
}
