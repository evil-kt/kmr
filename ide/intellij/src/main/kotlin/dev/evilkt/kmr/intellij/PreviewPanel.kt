package dev.evilkt.kmr.intellij

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.*
import com.intellij.ide.KeyboardAwareFocusOwner
import java.awt.event.KeyEvent
import java.util.concurrent.atomic.AtomicReference
import java.awt.image.BufferedImage
import javax.swing.*

/** Platform adapters own transport and rendering. Swing only consumes completed frames. */
interface PreviewBackend : AutoCloseable {
    fun run(events: PreviewEvents)
    fun request(command: String)
}

interface PreviewEvents {
    fun frame(image: BufferedImage)
    fun status(message: String, error: Boolean = false)
}

private data class Viewport(val width: Int, val height: Int) {
    override fun toString() = "$width × $height"
}

/** A project-scoped tool window surface. Old frames and errors never replace a newer session. */
class PreviewPanel(
    private val title: String,
    private val save: () -> Unit,
    private val create: () -> PreviewBackend
) : JPanel(BorderLayout()), Disposable {
    private val status = JLabel("就绪")
    private val details = JTextArea(3, 12).apply {
        lineWrap = true
        wrapStyleWord = true
        isEditable = false
        border = JBUI.Borders.empty(6)
    }
    private val errors = JScrollPane(details).apply { isVisible = false }
    private val screen = Surface()
    private val sizes = JComboBox(arrayOf(Viewport(390, 760), Viewport(768, 800), Viewport(1120, 720),
        Viewport(1440, 900)))
    private val play = JButton("启动")
    private val refresh = JButton("重载")
    private val restart = JButton("重启")
    @Volatile private var active: PreviewBackend? = null
    @Volatile private var disposed = false
    val currentImage: BufferedImage? get() = screen.image
    val message: String get() = status.text

    init {
        val bar = JPanel(FlowLayout(FlowLayout.LEADING, 4, 5))
        bar.add(play)
        bar.add(refresh)
        bar.add(restart)
        bar.add(sizes)
        add(bar, BorderLayout.NORTH)
        add(screen)
        val bottom = JPanel(BorderLayout()).apply {
            add(errors, BorderLayout.CENTER)
            status.border = JBUI.Borders.empty(7, 10)
            add(status, BorderLayout.SOUTH)
        }
        add(bottom, BorderLayout.SOUTH)
        play.addActionListener { if (active == null) start() else stop() }
        refresh.addActionListener { request("reload") }
        restart.toolTipText = "重启会清空当前运行状态"
        restart.addActionListener { request("restart") }
        sizes.addActionListener { resizePreview() }
        controls(false)
    }

    private fun resizePreview() {
        val view = sizes.selectedItem as Viewport
        active?.request("size ${view.width} ${view.height}")
    }

    private fun controls(running: Boolean) {
        play.text = if (running) "停止" else "启动"
        play.icon = if (running) com.intellij.icons.AllIcons.Actions.RestartStop else com.intellij.icons.AllIcons.Actions.Execute
        refresh.isEnabled = running
        restart.isEnabled = running
    }

    private fun showStatus(text: String, error: Boolean = false) {
        status.text = if (error) "预览未更新 · 修改后保存重试" else text
        status.foreground = if (error) JBColor.RED else UIManager.getColor("Label.foreground")
        errors.isVisible = error
        if (error) {
            details.text = text
            details.caretPosition = 0
        }
        revalidate()
    }

    fun start() {
        if (active != null || disposed) return
        val backend = try {
            save()
            create()
        } catch (e: Exception) {
            showStatus(e.message ?: e.toString(), true)
            return
        }
        active = backend
        controls(true)
        showStatus("启动中…")
        fun ui(action: () -> Unit) = SwingUtilities.invokeLater {
            if (active === backend && !disposed) action()
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                backend.run(object : PreviewEvents {
                    // Busy EDTs should paint the latest frame, never a backlog of old animations.
                    private val latest = AtomicReference<BufferedImage>()
                    override fun frame(image: BufferedImage) {
                        if (latest.getAndSet(image) == null) ui {
                            screen.image = latest.getAndSet(null)
                            if (!screen.isFocusable) screen.isFocusable = true
                            screen.repaint()
                        }
                    }
                    override fun status(message: String, error: Boolean) = ui { showStatus(message, error) }
                })
                ui { showStatus("已结束") }
            } catch (e: Exception) {
                ui { showStatus(e.message ?: e.toString(), true) }
            } finally {
                backend.close()
                ui {
                    screen.clear()
                    active = null
                    controls(false)
                }
            }
        }
        resizePreview()
    }

    private fun request(command: String) {
        save()
        active?.request(command)
    }

    fun stop() {
        val old = active ?: return
        screen.clear()
        active = null
        controls(false)
        play.isEnabled = false
        showStatus("停止中…")
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                old.close()
            } finally {
                SwingUtilities.invokeLater {
                    if (!disposed) {
                        play.isEnabled = true
                        showStatus("已停止")
                    }
                }
            }
        }
    }

    override fun dispose() {
        disposed = true
        stop()
    }

    private inner class Surface : JPanel(), KeyboardAwareFocusOwner {
        @Volatile var image: BufferedImage? = null
        private val input = PreviewInput(this) { if (image != null) active?.request(it) }

        init {
            background = JBColor(0xe8e9ec, 0x202124)
            isFocusable = false
        }

        override fun skipKeyEventDispatcher(event: KeyEvent) =
            isFocusOwner && image != null && input.handles(event)

        override fun getInputMethodRequests() = input

        fun clear() {
            isFocusable = false
            input.reset()
            input.target = Rectangle()
            image = null
            repaint()
        }

        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            val frame = image
            if (frame == null) {
                input.target = Rectangle()
                val text = "$title · Preview"
                g.color = JBColor.GRAY
                g.drawString(text, (width - g.fontMetrics.stringWidth(text)) / 2, height / 2)
                return
            }
            val available = JBUI.scale(20)
            val scale = minOf((width - available).toDouble() / frame.width,
                (height - available).toDouble() / frame.height).coerceAtLeast(0.0)
            val w = (frame.width * scale).toInt()
            val h = (frame.height * scale).toInt()
            val target = Rectangle((width - w) / 2, (height - h) / 2, w, h)
            input.target = target
            val copy = g.create() as Graphics2D
            try {
                copy.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                copy.drawImage(frame, target.x, target.y, w, h, null)
                if (isFocusOwner) {
                    copy.color = JBColor.BLUE
                    copy.drawRect(target.x - 1, target.y - 1, w + 1, h + 1)
                }
                input.paintComposition(copy)
            } finally {
                copy.dispose()
            }
        }
    }
}
