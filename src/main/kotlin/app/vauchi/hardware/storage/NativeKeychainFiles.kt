// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.storage

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

internal class NativeKeychainFiles(
    context: Context,
    private val maximumFrameBytes: Int,
    private val commit: (File, File) -> Unit = ::atomicReplace,
    private val openInput: (File) -> InputStream = ::openKeyFile,
    private val openWipe: (File) -> OutputStream = ::openKeyWipe,
) : KeychainFiles {
    private val root = context.filesDir
    private val directory = File(root, "keychain")
    private val cache = context.cacheDir

    override fun validate(name: String) {
        if (name.length !in 1..255 || name == "." || name == ".." || name.any { it == '/' || it == '\\' || it.isISOControl() }) {
            throw IOException("Invalid native key name")
        }
        val encoded = name.toByteArray(Charsets.UTF_8)
        if (encoded.size > 255 || encoded.toString(Charsets.UTF_8) != name) throw IOException("Invalid native key name")
        ensureDirectory()
        val file = File(directory, name)
        if (Files.isSymbolicLink(file.toPath()) || (file.exists() && !file.isFile)) throw IOException("Invalid native key file")
    }

    override fun read(name: String): ByteArray? {
        validate(name)
        val file = File(directory, name)
        if (!file.exists()) return null
        if (file.length() > maximumFrameBytes) throw IOException("Native key budget exceeded")
        return openInput(file).use { input ->
            val result = ByteArrayOutputStream(minOf(8192, maximumFrameBytes))
            val buffer = ByteArray(minOf(8192, maximumFrameBytes + 1))
            while (true) {
                val count = input.read(buffer, 0, minOf(buffer.size, maximumFrameBytes - result.size() + 1))
                if (count == -1) break
                if (count > maximumFrameBytes - result.size()) throw IOException("Native key budget exceeded")
                result.write(buffer, 0, count)
            }
            result.toByteArray()
        }
    }

    override fun write(
        name: String,
        bytes: ByteArray,
    ) {
        validate(name)
        if (bytes.size > maximumFrameBytes) throw IOException("Native key budget exceeded")
        val temporary = File.createTempFile("vauchi-keychain-", ".tmp", cache)
        try {
            FileOutputStream(temporary).use {
                it.write(bytes)
                it.fd.sync()
            }
            validate(name)
            commit(temporary, File(directory, name))
        } finally {
            if (temporary.exists() && !temporary.delete()) throw IOException("Native key cleanup failed")
        }
    }

    override fun delete(name: String) {
        validate(name)
        val file = File(directory, name)
        if (!file.exists()) return
        var failure: Exception? = null
        try {
            val length = file.length()
            if (length <= maximumFrameBytes) {
                openWipe(file).use { output ->
                    val zeros = ByteArray(minOf(8192, maximumFrameBytes))
                    var remaining = length
                    while (remaining > 0) {
                        val count = minOf(zeros.size.toLong(), remaining).toInt()
                        output.write(zeros, 0, count)
                        remaining -= count
                    }
                }
            }
        } catch (error: Exception) {
            failure = error
        }
        try {
            Files.deleteIfExists(file.toPath())
        } catch (error: Exception) {
            if (failure == null) failure = error
        }
        failure?.let { throw it }
    }

    override fun isEmpty(): Boolean {
        ensureDirectory()
        return (directory.listFiles() ?: throw IOException("Native key directory unavailable")).isEmpty()
    }

    private fun ensureDirectory() {
        if (Files.isSymbolicLink(directory.toPath()) || (!directory.isDirectory && !directory.mkdirs()) ||
            directory.canonicalFile.parentFile != root.canonicalFile
        ) {
            throw IOException("Invalid native key directory")
        }
    }
}

private fun atomicReplace(
    source: File,
    destination: File,
) {
    Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}

private fun openKeyFile(file: File): InputStream = Files.newInputStream(file.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)

private fun openKeyWipe(file: File): OutputStream =
    Files.newOutputStream(file.toPath(), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
