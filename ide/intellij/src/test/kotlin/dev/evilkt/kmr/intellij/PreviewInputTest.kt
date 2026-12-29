package dev.evilkt.kmr.intellij

import java.awt.Rectangle
import java.awt.event.*
import java.text.AttributedString
import java.util.Base64
import javax.swing.JPanel
import kotlin.test.*

class PreviewInputTest {
    private val view = JPanel()
    private val commands = mutableListOf<String>()
    private val input = PreviewInput(view) { commands.add(it) }.apply { target = Rectangle(20, 15, 200, 400) }

    @Test fun capturesPointerUntilReleaseAndCancelsOnFocusLoss() {
        fun pointer(id: Int, x: Int, y: Int) = MouseEvent(view, id, 0, 0, x, y, 1, false, MouseEvent.BUTTON1)
        input.mousePressed(pointer(MouseEvent.MOUSE_PRESSED, 0, 0))
        assertTrue(commands.isEmpty())
        input.mousePressed(pointer(MouseEvent.MOUSE_PRESSED, 120, 115))
        input.mouseDragged(pointer(MouseEvent.MOUSE_DRAGGED, -8, 500))
        repeat(2) { input.keyPressed(KeyEvent(view, KeyEvent.KEY_PRESSED, 0, 0, KeyEvent.VK_RIGHT, KeyEvent.CHAR_UNDEFINED)) }
        input.focusLost(FocusEvent(view, FocusEvent.FOCUS_LOST))
        input.mouseReleased(pointer(MouseEvent.MOUSE_RELEASED, 100, 300))
        assertEquals(listOf("down 0.5 0.25", "drag 0.0 1.0", "key down right 0", "key repeat right 0",
            "up 0.0 1.0", "key up right 0"), commands)
    }

    @Test fun preservesFractionalWheelMovementAtDifferentScales() {
        for (mods in listOf(0, InputEvent.SHIFT_DOWN_MASK, InputEvent.META_DOWN_MASK)) {
            input.mouseWheelMoved(MouseWheelEvent(view, MouseEvent.MOUSE_WHEEL, 0, mods, 120, 215, 0, 0, 0, false,
                MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, 0, -0.5))
        }
        assertEquals(listOf("wheel 0.5 0.5 0.0 -0.05", "wheel 0.5 0.5 -0.1 0.0"), commands)
    }

    @Test fun sendsOnlyCommittedCharactersAndPreservesSupplementaryCodePoints() {
        fun ime(value: String, committed: Int) = input.inputMethodTextChanged(InputMethodEvent(view,
            InputMethodEvent.INPUT_METHOD_TEXT_CHANGED, AttributedString(value).iterator, committed, null, null))
        ime("hu", 0)
        ime("湖xin", 1)
        ime("心", 1)
        for (ch in "📚") input.keyTyped(KeyEvent(view, KeyEvent.KEY_TYPED, 0, 0, KeyEvent.VK_UNDEFINED, ch))
        val values = commands.map { Base64.getDecoder().decode(it.removePrefix("text ")).decodeToString() }
        assertEquals(listOf("湖", "心", "📚"), values)
        assertFalse(input.handles(KeyEvent(view, KeyEvent.KEY_PRESSED, 0, InputEvent.META_DOWN_MASK, KeyEvent.VK_S, 's')))
    }
}
