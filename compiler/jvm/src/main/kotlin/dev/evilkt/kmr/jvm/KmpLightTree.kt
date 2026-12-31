package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.syntax.parseKotlin
import org.jetbrains.kotlin.KtNodeTypes
import org.jetbrains.kotlin.KtOffsetsOnlySourceElement
import org.jetbrains.kotlin.KtSourceFile
import org.jetbrains.kotlin.com.intellij.lang.LighterASTNode
import org.jetbrains.kotlin.com.intellij.openapi.util.Ref
import org.jetbrains.kotlin.com.intellij.psi.tree.IElementType
import org.jetbrains.kotlin.com.intellij.util.diff.FlyweightCapableTreeStructure
import org.jetbrains.kotlin.diagnostics.DiagnosticContext
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.KtDiagnostic
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.builder.FirSyntaxErrors
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.languageVersionSettings
import org.jetbrains.kotlin.fir.lightTree.converter.LightTreeRawFirDeclarationBuilder
import org.jetbrains.kotlin.fir.resolve.providers.firProvider
import org.jetbrains.kotlin.fir.resolve.providers.impl.FirProviderImpl
import org.jetbrains.kotlin.fir.session.sourcesToPathsMapper
import org.jetbrains.kotlin.kmp.lexer.KtTokens as SyntaxTokens
import org.jetbrains.kotlin.kmp.parser.KtNodeTypes as SyntaxNodes
import org.jetbrains.kotlin.kmp.tree.LightNode
import org.jetbrains.kotlin.kmp.tree.LightSyntaxTree
import org.jetbrains.kotlin.kmp.utils.kmpId
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.readSourceFileWithMapping
import java.lang.reflect.Modifier

/**
 * Kotlin 2.5's KotlinLightAstNode exposes one placeholder token type. Several
 * FIR checkers inspect the actual val/var and actual tokens on source elements.
 * Invert K2's own ID table to present those types without creating PSI files.
 */
private val typesById: Map<Int, IElementType> by lazy {
    buildMap {
        for (owner in listOf(KtTokens::class.java, KtNodeTypes::class.java)) {
            for (field in owner.fields) {
                if (!Modifier.isStatic(field.modifiers) || !IElementType::class.java.isAssignableFrom(field.type)) continue
                val token = field.get(null) as IElementType
                val id = token.kmpId()
                if (id <= 0) continue
                val previous = put(id, token)
                check(previous == null || previous === token) { "Conflicting Kotlin token ID $id" }
            }
        }
    }
}

private class KmpLightTree(private val tree: LightSyntaxTree) : FlyweightCapableTreeStructure<LighterASTNode> {
    private data class Node(val tree: LightSyntaxTree, val index: LightNode) : LighterASTNode {
        override fun getTokenType(): IElementType {
            val type = tree.getType(index)
            val id = SyntaxNodes.getElementTypeId(type).takeIf { it != 0 } ?: SyntaxTokens.getElementTypeId(type)
            return checkNotNull(typesById[id]) { "No Kotlin 2.5 token for $type ($id)" }
        }

        override fun getStartOffset() = tree.getStartOffset(index)
        override fun getEndOffset() = tree.getEndOffset(index)
        override fun toString() = tree.getText(index).toString()
    }

    override fun getRoot(): LighterASTNode = Node(tree, tree.getRoot())
    override fun getParent(node: LighterASTNode): LighterASTNode? =
        tree.getParent((node as Node).index)?.let { Node(tree, it) }

    override fun getChildren(parent: LighterASTNode, into: Ref<Array<LighterASTNode>>): Int {
        val children = tree.getChildren((parent as Node).index)
        into.set(if (children.isEmpty()) LighterASTNode.EMPTY_ARRAY else Array(children.size) { Node(tree, children[it]) })
        return children.size
    }

    override fun disposeChildren(nodes: Array<out LighterASTNode>?, count: Int) = Unit
    override fun getStartOffset(node: LighterASTNode) = node.startOffset
    override fun getEndOffset(node: LighterASTNode) = node.endOffset
    override fun toString(node: LighterASTNode) = tree.getText((node as Node).index)
}

/** Replace only parsing in K2's buildFirViaLightTree, including source registration. */
internal fun FirSession.buildKmpFir(file: KtSourceFile, diagnostics: DiagnosticReporter): FirFile? {
    val path = requireNotNull(file.path)
    val (text, lines) = file.getContentsAsStream().reader(Charsets.UTF_8).use { it.readSourceFileWithMapping() }
    val syntax = parseKotlin(text)
    if (syntax.errors.isNotEmpty()) {
        val context = object : DiagnosticContext {
            override val containingFile = file
            override val languageVersionSettings = this@buildKmpFir.languageVersionSettings
            override fun isDiagnosticSuppressed(diagnostic: KtDiagnostic) = false
        }
        for (error in syntax.errors) {
            val source = KtOffsetsOnlySourceElement(error.start, error.end)
            diagnostics.reportOn(source, FirSyntaxErrors.SYNTAX, error.message, context)
        }
        return null
    }
    val provider = firProvider as FirProviderImpl
    val tree = KmpLightTree(syntax.tree)
    val builder = LightTreeRawFirDeclarationBuilder(this, provider.kotlinScopeProvider, tree)
    return builder.convertFile(tree.root, file, lines).also {
        provider.recordFile(it)
        sourcesToPathsMapper.registerFileSource(requireNotNull(it.source), path)
    }
}
