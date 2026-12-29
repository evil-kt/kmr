package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.compiler.CallDemand
import dev.evilkt.kmr.compiler.ForeignImport
import dev.evilkt.kmr.compiler.ForeignUses
import dev.evilkt.kmr.compiler.Span
import org.jetbrains.kotlin.psi.*

/** Collect syntax before FIR resolves names. Never treat comments, strings or local aliases as modules. */
fun collectForeignUses(files: Collection<KtFile>, roots: Set<String>): ForeignUses {
    val imports = mutableListOf<ForeignImport>()
    val wildcardNames = sortedMapOf<String, MutableSet<String>>()
    val inheritedNames = sortedSetOf<String>()
    val selectors = sortedSetOf<String>()
    val calls = linkedSetOf<CallDemand>()
    val bases = sortedSetOf<String>()
    val constructed = sortedSetOf<String>()
    for (file in files) {
        val names = sortedSetOf<String>()
        val wildcard = mutableSetOf<String>()
        val localBases = mutableSetOf<String>()
        val aliases = mutableMapOf<String, String>()
        for (directive in file.importDirectives) {
            val path = directive.importedFqName?.asString() ?: continue
            if (path.substringBefore('.') !in roots) continue
            val range = directive.textRange
            val entry = ForeignImport(path, directive.isAllUnder, directive.aliasName,
                Span(file.name, range.startOffset, range.endOffset))
            imports += entry
            if (entry.wildcard) wildcard += path
            else aliases[entry.visibleName] = path.substringAfterLast('.')
        }
        fun original(name: String) = aliases[name] ?: name
        file.accept(object : KtTreeVisitorVoid() {
            override fun visitImportDirective(importDirective: KtImportDirective) {}
            override fun visitPackageDirective(directive: KtPackageDirective) {}
            override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
                if (expression !is KtNameReferenceExpression) return
                val name = expression.getReferencedName()
                val parent = expression.parent
                val ref = if (parent is KtCallExpression && parent.calleeExpression == expression) parent else expression
                val qualified = ref.parent as? KtQualifiedExpression
                if (qualified?.selectorExpression == ref || ref.parent is KtCallableReferenceExpression) selectors += name
                else if (parent !is KtValueArgumentName) names += original(name)
            }

            override fun visitCallExpression(expression: KtCallExpression) {
                val callee = expression.calleeExpression as? KtNameReferenceExpression
                if (callee != null) {
                    val args = expression.valueArgumentList?.arguments.orEmpty()
                    val keys = args.mapNotNull { it.getArgumentName()?.asName?.asString() }
                    calls += CallDemand(original(callee.getReferencedName()), keys.sorted(), args.size - keys.size,
                        expression.lambdaArguments.isNotEmpty())
                }
                super.visitCallExpression(expression)
            }

            override fun visitSuperTypeListEntry(specifier: KtSuperTypeListEntry) {
                val name = (specifier.typeReference?.typeElement as? KtUserType)?.referencedName
                if (name != null) {
                    localBases += original(name)
                    bases += original(name)
                    if (specifier is KtSuperTypeCallEntry) constructed += original(name)
                }
                super.visitSuperTypeListEntry(specifier)
            }

            override fun visitNamedFunction(function: KtNamedFunction) {
                function.name?.let { selectors += it }
                super.visitNamedFunction(function)
            }
        })
        for (namespace in wildcard) wildcardNames.getOrPut(namespace) { sortedSetOf() }.addAll(names)
        if (localBases.isNotEmpty() && (wildcard.isNotEmpty() || localBases.any { it in aliases.values })) {
            inheritedNames += names
        }
    }
    return ForeignUses(imports, wildcardNames, inheritedNames, selectors, calls, bases, constructed)
}

/** For static qualifiers for which FIR does not expose a callable reference.
 * Never pick the last same-named class registered by another library. */
fun <T : Any> KtFile.importedClassifier(name: String, types: Map<String, T>): T? {
    for (directive in importDirectives) {
        if (directive.importedName?.asString() == name) {
            types[directive.importedFqName?.asString()]?.let { return it }
        }
    }
    val local = if (packageFqName.isRoot) name else "${packageFqName.asString()}.$name"
    types[local]?.let { return it }
    return importDirectives.filter { it.isAllUnder }.mapNotNull {
        types["${it.importedFqName?.asString()}.$name"]
    }.distinct().singleOrNull()
}

/** Names a platform DSL references in an implicit dependency. */
fun referencedTypes(file: KtFile): Set<String> {
    val declared = file.declarations.filterIsInstance<KtNamedDeclaration>().mapNotNull { it.name }.toSet()
    val types = sortedSetOf<String>()
    file.accept(object : KtTreeVisitorVoid() {
        override fun visitUserType(type: KtUserType) {
            type.referencedName?.let { if (it !in declared) types += it }
            super.visitUserType(type)
        }
    })
    return types
}
