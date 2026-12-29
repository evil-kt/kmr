@file:OptIn(org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class)

package dev.evilkt.kmr.k2

import dev.evilkt.kmr.compiler.FrontendExtension
import org.jetbrains.kotlin.cli.extensionsStorage
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.KotlinCompilerVersion
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter

/** An in-process registration. Create a new registrar for each compilation attempt. */
class FirPlugin(
    override val id: String,
    override val version: String,
    override val configurationKey: String = "",
    val create: () -> FirExtensionRegistrar
) : FrontendExtension

/** Order is significant. Hold factories, never sessions or created registrars. */
class FirExtensions(extensions: List<FrontendExtension>) {
    private val plugins = extensions.map {
        require(it is FirPlugin) { "Unsupported K2 frontend extension ${it.id}" }
        require(it.id.isNotBlank() && it.version.isNotBlank()) { "Missing FIR plugin id or version" }
        it
    }

    init {
        require(plugins.distinctBy { it.id }.size == plugins.size) { "Duplicate FIR plugin id" }
    }

    val fingerprint: List<List<String>> =
        listOf(listOf("k2", KotlinCompilerVersion.VERSION)) +
            plugins.map { listOf(it.id, it.version, it.configurationKey) }

    val isEmpty: Boolean get() = plugins.isEmpty()

    fun createRegistrars(): List<FirExtensionRegistrar> = plugins.map { it.create() }

    /** Install once, before constructing any source or library session. */
    fun install(configuration: CompilerConfiguration) {
        if (plugins.isEmpty()) return
        val storage = requireNotNull(configuration.extensionsStorage) { "Missing K2 extension storage" }
        with(storage) {
            for (registrar in createRegistrars()) FirExtensionRegistrarAdapter.registerExtension(registrar)
        }
    }

    companion object {
        /** Fresh source sessions borrowing retained FIR need the same registrations as a cold run. */
        fun registrars(configuration: CompilerConfiguration): List<FirExtensionRegistrar> =
            requireNotNull(configuration.extensionsStorage)[FirExtensionRegistrarAdapter].map {
                require(it is FirExtensionRegistrar) { "Unsupported FIR registrar ${it.javaClass.name}" }
                it
            }
    }
}
