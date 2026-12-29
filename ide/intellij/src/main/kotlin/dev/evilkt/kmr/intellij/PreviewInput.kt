package dev.evilkt.kmr.intellij

import java.awt.*
import java.awt.event.*
import java.awt.font.TextHitInfo
import java.awt.im.InputMethodRequests
import java.text.AttributedCharacterIterator
import java.text.AttributedString
import java.util.Base64
import javax.swing.JComponent
import javax.swing.SwingUtilities

/** Translate only events owned by the preview. Coordinates and wheel deltas are fractions of the painted frame. */
internal class PreviewInput(private val view: JComponent, private val send: (String) -> Unit) :
    MouseAdapter(), KeyListener, FocusListener, InputMethodListener, InputMethodRequests {
    var target = Rectangle()
    private var drag: String? = null
    private var anchor = Point()
    private val pressed = mutableMapOf<Int, String>()
    private var high: Char? = null
    private var composing = ""

    init {
        view.focusTraversalKeysEnabled = false
        view.enableInputMethods(true)
        view.addMouseListener(this)
        view.addMouseMotionListener(this)
        view.addMouseWheelListener(this)
        view.addFocusListener(this)
        view.addInputMethodListener(this)
        view.addKeyListener(this)
    }

    private fun coords(e: MouseEvent): String {
        val x = ((e.x - target.x).toDouble() / target.width.coerceAtLeast(1)).coerceIn(0.0, 1.0)
        val y = ((e.y - target.y).toDouble() / target.height.coerceAtLeast(1)).coerceIn(0.0, 1.0)
        return "$x $y"
    }

    override fun mousePressed(e: MouseEvent) {
        if (!SwingUtilities.isLeftMouseButton(e) || !target.contains(e.point)) return
        view.requestFocusInWindow()
        anchor = e.point
        drag = coords(e)
        send("down $drag")
    }

    override fun mouseDragged(e: MouseEvent) {
        if (drag == null) return
        drag = coords(e)
        send("drag $drag")
    }

    override fun mouseReleased(e: MouseEvent) {
        if (drag == null || !SwingUtilities.isLeftMouseButton(e)) return
        drag = null
        send("up ${coords(e)}")
    }

    override fun mouseMoved(e: MouseEvent) {
        if (target.contains(e.point)) send("move ${coords(e)}")
    }

    override fun mouseWheelMoved(e: MouseWheelEvent) {
        if (!target.contains(e.point) || e.isControlDown || e.isMetaDown) return
        val pixels = e.preciseWheelRotation * if (e.scrollType == MouseWheelEvent.WHEEL_BLOCK_SCROLL)
            (if (e.isShiftDown) target.width else target.height) * 0.9 else 40.0
        if (!pixels.isFinite() || pixels == 0.0) return
        val dx = if (e.isShiftDown) pixels / target.width else 0.0
        val dy = if (e.isShiftDown) 0.0 else pixels / target.height
        send("wheel ${coords(e)} $dx $dy")
        e.consume()
    }

    private fun key(e: KeyEvent): String? = when (e.keyCode) {
        KeyEvent.VK_LEFT -> "left"
        KeyEvent.VK_RIGHT -> "right"
        KeyEvent.VK_UP -> "up"
        KeyEvent.VK_DOWN -> "down"
        KeyEvent.VK_PAGE_DOWN -> "pageDown"
        KeyEvent.VK_PAGE_UP -> "pageUp"
        KeyEvent.VK_HOME -> "home"
        KeyEvent.VK_END -> "end"
        KeyEvent.VK_ESCAPE -> "escape"
        KeyEvent.VK_ENTER -> "enter"
        KeyEvent.VK_BACK_SPACE -> "backspace"
        KeyEvent.VK_DELETE -> "delete"
        KeyEvent.VK_TAB -> if (!e.isControlDown && !e.isMetaDown) "tab" else null
        KeyEvent.VK_SPACE -> if (!e.isControlDown && !e.isMetaDown) "space" else null
        else -> if ((!e.isControlDown && !e.isMetaDown) || e.isAltDown) null else when (e.keyCode) {
            KeyEvent.VK_A, KeyEvent.VK_C, KeyEvent.VK_F, KeyEvent.VK_V, KeyEvent.VK_X, KeyEvent.VK_Z,
            KeyEvent.VK_0, KeyEvent.VK_1, KeyEvent.VK_2 -> e.keyCode.toChar().lowercase()
            KeyEvent.VK_MINUS -> "minus"
            KeyEvent.VK_EQUALS -> "equal"
            else -> null
        }
    }

    fun handles(e: KeyEvent) = e.keyCode in pressed || key(e) != null

    override fun keyPressed(e: KeyEvent) {
        val name = key(e) ?: return
        val action = if (pressed.put(e.keyCode, name) == null) "down" else "repeat"
        val mods = (if (e.isShiftDown) 1 else 0) + (if (e.isControlDown) 2 else 0) +
            (if (e.isAltDown) 4 else 0) + (if (e.isMetaDown) 8 else 0)
        send("key $action $name $mods")
        e.consume()
    }

    override fun keyReleased(e: KeyEvent) {
        val name = pressed.remove(e.keyCode) ?: return
        send("key up $name 0")
        e.consume()
    }

    private fun commit(text: String) {
        if (text.isNotEmpty()) send("text " + Base64.getEncoder().encodeToString(text.toByteArray()))
    }

    override fun keyTyped(e: KeyEvent) {
        val c = e.keyChar
        if (e.isMetaDown || e.isControlDown || c == KeyEvent.CHAR_UNDEFINED || c.isISOControl()) return
        e.consume()
        if (c == ' ' && KeyEvent.VK_SPACE in pressed) return
        val first = high
        high = c.takeIf { it.isHighSurrogate() }
        if (c.isLowSurrogate()) {
            if (first != null) commit("$first$c")
        } else if (high == null) commit(c.toString())
    }

    override fun focusGained(e: FocusEvent) = view.repaint()
    override fun focusLost(e: FocusEvent) = reset()

    fun reset() {
        drag?.let { send("up $it") }
        drag = null
        pressed.values.forEach { send("key up $it 0") }
        pressed.clear()
        high = null
        composing = ""
        view.repaint()
    }

    // The IME belongs to the IDE. Only committed text crosses the process boundary.
    override fun inputMethodTextChanged(e: InputMethodEvent) {
        val text = e.text?.let { it -> buildString {
            for (index in it.beginIndex until it.endIndex) append(it.setIndex(index))
        } }.orEmpty()
        commit(text.take(e.committedCharacterCount))
        composing = text.drop(e.committedCharacterCount)
        view.repaint()
        e.consume()
    }

    override fun caretPositionChanged(e: InputMethodEvent) = e.consume()

    fun paintComposition(g: Graphics) {
        if (composing.isEmpty()) return
        val width = g.fontMetrics.stringWidth(composing) + 8
        val x = anchor.x.coerceAtMost(view.width - width).coerceAtLeast(0)
        val y = anchor.y.coerceAtLeast(g.fontMetrics.height)
        g.color = view.background
        g.fillRect(x, y - g.fontMetrics.height, width, g.fontMetrics.height + 2)
        g.color = view.foreground
        g.drawString(composing, x + 4, y - g.fontMetrics.descent)
    }

    override fun getTextLocation(offset: TextHitInfo?): Rectangle {
        val point = Point(anchor)
        if (view.isShowing) SwingUtilities.convertPointToScreen(point, view)
        return Rectangle(point.x, point.y, 1, 2)
    }

    override fun getLocationOffset(x: Int, y: Int): TextHitInfo? = null
    override fun getInsertPositionOffset() = 0
    override fun getCommittedTextLength() = 0
    override fun getCommittedText(begin: Int, end: Int, attributes: Array<out AttributedCharacterIterator.Attribute>?) =
        AttributedString("").iterator
    override fun cancelLatestCommittedText(attributes: Array<out AttributedCharacterIterator.Attribute>?) = null
    override fun getSelectedText(attributes: Array<out AttributedCharacterIterator.Attribute>?) = null
}
