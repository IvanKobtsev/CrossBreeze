package dev.crossbreeze.jetbrains

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonParseException
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VFileProperty
import com.intellij.openapi.vfs.newvfs.ManagingFS
import java.io.StringReader
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Merge independently edited config fields without overwriting another screen's changes. */
internal object XcssConfigFiles {
    data class Snapshot(val path: Path, val text: String?, val json: JsonObject)

    fun parse(text: String): JsonObject {
        try {
            val reader = JsonReader(StringReader(text)).apply { strictness = Strictness.STRICT }
            val value = JsonParser.parseReader(reader)
            require(reader.peek() == JsonToken.END_DOCUMENT && value.isJsonObject) {
                "XCSS config must contain a JSON object. Fix the file in the editor, then Reset."
            }
            return value.asJsonObject
        } catch (error: IOException) {
            throw IllegalArgumentException("Invalid JSON. Fix the configuration file in the editor, then Reset.", error)
        } catch (error: JsonParseException) {
            throw IllegalArgumentException("Invalid JSON. Fix the configuration file in the editor, then Reset.", error)
        }
    }

    fun read(path: Path): Snapshot {
        val file = WriteAction.compute<com.intellij.openapi.vfs.VirtualFile?, RuntimeException> {
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)?.also { it.refresh(false, false) }
        }
        val documents = FileDocumentManager.getInstance()
        file?.let { ManagingFS.getInstance().flushPendingUpdates(it) }
        require(file == null || documents.getCachedDocument(file)?.let(documents::isDocumentUnsaved) != true) {
            "Save configuration changes in the editor, then Reset (or reimport the CrossFigma snapshot)."
        }
        val text = if (Files.exists(path)) Files.readString(path) else null
        return Snapshot(path, text, text?.let(::parse) ?: JsonObject())
    }

    fun write(project: Project, baseline: Snapshot, changes: Map<String, JsonElement?>): Snapshot {
        var result: Snapshot? = null
        WriteCommandAction.runWriteCommandAction(project, "Update XCSS configuration", null, Runnable {
            val current = read(baseline.path)
            require(baseline.text == null || current.text != null) {
                "Configuration was deleted. Reset before creating it again."
            }
            for (key in changes.keys) {
                require(current.json[key] == baseline.json[key]) {
                    "Configuration field '$key' changed elsewhere. Reset to load it (or reimport the CrossFigma snapshot). Your edits have been kept."
                }
            }
            val directory = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(baseline.path.parent)) {
                "The configuration directory no longer exists."
            }
            require(generateSequence(directory) { it.parent }.none { it.`is`(VFileProperty.SYMLINK) }) {
                "Cannot edit configuration through a symbolic link."
            }
            val existing = directory.findChild(baseline.path.fileName.toString())
            require(directory.isWritable && existing?.isWritable != false) { "Configuration is read-only." }
            require(existing?.isDirectory != true && existing?.`is`(VFileProperty.SYMLINK) != true) {
                "Configuration must be a regular file."
            }
            val merged = current.json.deepCopy()
            changes.forEach { (key, value) -> if (value == null) merged.remove(key) else merged.add(key, value) }
            val text = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(merged) + "\n"
            CommandProcessor.getInstance().markCurrentCommandAsGlobal(project)
            val file = existing ?: directory.createChildData(this, baseline.path.fileName.toString())
            val documents = FileDocumentManager.getInstance()
            val document = requireNotNull(documents.getDocument(file)) { "Cannot edit configuration as text." }
            document.setText(text)
            documents.saveDocument(document)
            // Native CLI consumers read the filesystem immediately after Apply/Generate.
            ManagingFS.getInstance().flushPendingUpdates(file)
            require(!documents.isDocumentUnsaved(document)) { "Could not save configuration. Check file permissions." }
            result = Snapshot(baseline.path, text, merged)
        })
        return requireNotNull(result)
    }
}
