package be.miro.onecast.ui

import android.content.Context
import android.view.View
import androidx.appcompat.app.AlertDialog
import be.miro.onecast.R
import com.google.android.material.snackbar.Snackbar

/**
 * The app's AlertDialog builder: use it instead of `AlertDialog.Builder`. It's the same builder,
 * except that under the Material 3 theme the dialog is created straight away and finished by
 * [Material3.styleDialog], so it opens as an M3 dialog rather than SESL's bottom sheet-like one.
 */
class DialogBuilder(context: Context) : AlertDialog.Builder(context) {
    override fun create(): AlertDialog = super.create().also { dialog ->
        if (Material3.isActive(dialog.context)) {
            // Dialog.create() runs onCreate now (show() then skips it), so the views exist to style.
            dialog.create()
            Material3.styleDialog(dialog)
        }
    }
}

/**
 * Show this confirmation dialog with its confirm button in the design system's `danger` colour —
 * for actions that delete or remove something. The title should already be the question
 * ("Delete 3 downloads?") and the button repeat its verb ("Delete").
 */
fun AlertDialog.Builder.showDestructive(): AlertDialog {
    val dialog = create()
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setTextColor(DesignTokens.danger(dialog.context))
    }
    dialog.show()
    return dialog
}

/**
 * A brief confirmation with an Undo action, for anything the user can take back (marking played,
 * changing Up Next). Stays up for about 6 seconds, as the design system asks for a toast with an
 * action. Shown above [anchor] when one is given and visible (the mini-player), so it doesn't
 * cover it.
 */
fun showUndo(root: View, message: CharSequence, anchor: View? = null, undo: () -> Unit) {
    val bar = Snackbar.make(root, message, UNDO_DURATION_MS)
        .setAction(R.string.undo) { undo() }
    if (anchor != null && anchor.isShown && anchor.height > 0) bar.anchorView = anchor
    bar.show()
}

private const val UNDO_DURATION_MS = 6000
