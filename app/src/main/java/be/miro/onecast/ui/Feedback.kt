package be.miro.onecast.ui

import android.app.Activity
import android.content.Context
import android.view.View
import android.widget.Toast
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
 * cover it. From inside a bottom sheet it goes above the sheet, which would otherwise hide it (a
 * sheet is lifted higher than a snackbar).
 */
fun showUndo(root: View, message: CharSequence, anchor: View? = null, undo: () -> Unit) {
    val bar = Snackbar.make(root, message, UNDO_DURATION_MS)
        .setAction(R.string.undo) { undo() }
    // View?: there's no sheet on most screens, and a plain findViewById would be taken as non-null.
    val above = anchor ?: root.rootView.findViewById<View?>(com.google.android.material.R.id.design_bottom_sheet)
    if (above != null && above.isShown && above.height > 0) bar.anchorView = above
    bar.showStyled()
}

/** Show this snackbar, as an M3 one under the Material 3 theme ([Material3.styleSnackbar]). */
fun Snackbar.showStyled() {
    Material3.styleSnackbar(this)
    show()
}

/**
 * A short message with no action. Under the Material 3 theme it's a snackbar on [context]'s screen
 * (above the FAB or mini-player when one shows), as M3 has no toasts; otherwise, or when there's no
 * screen to show it on (an application context, a screen that's closing), a system toast.
 */
fun showMessage(context: Context, message: CharSequence, long: Boolean = false) {
    val activity = context as? Activity
    val root = activity?.takeIf { Material3.isActive(it) && !it.isFinishing && !it.isDestroyed }
        ?.findViewById<View>(android.R.id.content)
    if (root == null) {
        Toast.makeText(context, message, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
        return
    }
    val bar = Snackbar.make(root, message, if (long) Snackbar.LENGTH_LONG else Snackbar.LENGTH_SHORT)
    val anchor = listOf(R.id.add_fab, R.id.mini_player)
        .firstNotNullOfOrNull { id -> activity.findViewById<View>(id)?.takeIf { it.isShown && it.height > 0 } }
    if (anchor != null) bar.anchorView = anchor
    bar.showStyled()
}

fun showMessage(context: Context, message: Int, long: Boolean = false) =
    showMessage(context, context.getText(message), long)

private const val UNDO_DURATION_MS = 6000
