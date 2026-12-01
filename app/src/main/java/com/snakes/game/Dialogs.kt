package com.snakes.game

import android.app.Activity
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import com.google.android.material.dialog.MaterialAlertDialogBuilder

object Dialogs {
    fun askText(a: Activity, title: String, initial: String, onOk: (String) -> Unit) {
        val input = EditText(a).apply {
            setText(initial)
            setSelection(initial.length)
            hint = "Folder name"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        }
        val pad = (20 * a.resources.displayMetrics.density).toInt()
        val box = FrameLayout(a).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(a)
            .setTitle(title)
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("OK") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) onOk(name.take(60))
            }
            .show()
    }

    /**
     * Lets the user choose where to move things. Calls back with either an existing
     * folder id ("" = main vault) or, for a brand-new folder, null + its name.
     */
    fun pickFolder(
        a: Activity,
        folders: List<VaultFolder>,
        current: String,
        onPicked: (folderId: String?, newFolderName: String?) -> Unit,
    ) {
        val labels = ArrayList<String>()
        val ids = ArrayList<String?>()
        if (current.isNotEmpty()) {
            labels.add("Main vault (no folder)")
            ids.add("")
        }
        folders.filter { it.id != current }.sortedBy { it.name.lowercase() }.forEach {
            labels.add(it.name)
            ids.add(it.id)
        }
        labels.add("+ New folder…")
        ids.add(null)

        MaterialAlertDialogBuilder(a)
            .setTitle("Move to")
            .setItems(labels.toTypedArray()) { _, which ->
                val id = ids[which]
                if (id == null) {
                    askText(a, "New folder", "") { name -> onPicked(null, name) }
                } else {
                    onPicked(id, null)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
