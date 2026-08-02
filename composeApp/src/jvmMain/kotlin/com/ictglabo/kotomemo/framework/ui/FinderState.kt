package com.ictglabo.kotomemo.framework.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange

class FinderState {
    enum class Mode { Find, Replace }

    var visible by mutableStateOf(false)
    var mode by mutableStateOf(Mode.Find)
    var query by mutableStateOf("")
    var replacement by mutableStateOf("")
    var regex by mutableStateOf(false)
    var caseSensitive by mutableStateOf(false)
    var lastMatchCount by mutableStateOf(0)
    var lastReplaceCount by mutableStateOf(-1)
    var wrappedAround by mutableStateOf(false)
    var focusTick by mutableStateOf(0)

    /** Restricts Find/Replace to a text range instead of the whole
     * buffer. Captured when the bar opens (or switches between
     * Find/Replace) and kept live afterward - EditorState.applyTabValue
     * re-derives it from the editor's selection on every real user
     * selection change, so selecting something new re-scopes to it and
     * deselecting clears it back to "whole document" (null). */
    var scope by mutableStateOf<IntRange?>(null)

    /** Gates live scope tracking (EditorState.applyTabValue). Moving
     * focus to this bar's own query field steals focus away from the
     * editor's BasicTextField, which - as a side effect of losing focus,
     * not of anything the user did to their selection - fires one or
     * more onValueChange calls with the selection collapsed. A "skip
     * exactly the next call" flag turned out not to be reliable (the
     * blur can produce more than one such call), so instead this starts
     * false on open and only flips true once the editor's BasicTextField
     * reports real focus again (EditorState.onEditorFocusChanged, wired
     * from EditorPane's onFocusChanged) - i.e. once the user has
     * actually clicked back into the editor. Any number of spurious
     * blur-driven calls before that point are ignored, since none of
     * them can arm it; live tracking only starts responding once we have
     * positive proof the editor - not the bar - has focus again. */
    var armed by mutableStateOf(false)

    fun toggleFind(selection: TextRange? = null) {
        if (visible && mode == Mode.Find) {
            hide()
        } else {
            mode = Mode.Find
            visible = true
            focusTick++
            scope = scopeFrom(selection)
            armed = false
        }
    }

    fun toggleReplace(selection: TextRange? = null) {
        if (visible && mode == Mode.Replace) {
            hide()
        } else {
            mode = Mode.Replace
            visible = true
            focusTick++
            scope = scopeFrom(selection)
            armed = false
        }
    }

    fun hide() {
        visible = false
        lastReplaceCount = -1
        wrappedAround = false
        scope = null
        armed = false
    }

    private fun scopeFrom(selection: TextRange?): IntRange? =
        selection?.takeIf { !it.collapsed }?.let { it.min until it.max }
}
