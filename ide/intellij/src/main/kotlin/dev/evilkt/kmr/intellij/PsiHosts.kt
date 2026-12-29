package dev.evilkt.kmr.intellij

import com.intellij.psi.PsiFile
import org.jetbrains.kotlin.psi.KtFile

/** Loaded only by a descriptor with a dependency on the active Kotlin PSI owner. */
abstract class PsiHost(private val owner: String) : KotlinHost {
    override fun capture(file: PsiFile): DocumentSnapshot? {
        if (file !is KtFile) return null
        return DocumentSnapshot(owner, file.text, file.declarations.mapNotNull { it.name })
    }
}

class OfficialKotlin : PsiHost("org.jetbrains.kotlin")
class KSharpKotlin : PsiHost("dev.dotktr")
class EvilKotlin : PsiHost("dev.evilkt.kotlin")
