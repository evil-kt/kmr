package dev.evilkt.kmr.intellij

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.psi.PsiFile

/** No Kotlin PSI types escape the optional host implementation or the IDE read action. */
data class DocumentSnapshot(val owner: String, val text: String, val declarations: List<String>)

interface KotlinHost {
    fun capture(file: PsiFile): DocumentSnapshot?

    companion object {
        val EP = ExtensionPointName.create<KotlinHost>("dev.evilkt.kmr.kotlinHost")
        fun read(file: PsiFile): DocumentSnapshot? = EP.extensionList.singleOrNull()?.capture(file)
    }
}
