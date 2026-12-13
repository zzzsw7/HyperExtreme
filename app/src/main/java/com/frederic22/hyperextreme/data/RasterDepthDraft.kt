package com.frederic22.hyperextreme.data

import java.io.File
import java.util.UUID

/** 只在退出时比较文件，忽略重新选图产生的时间戳和草稿后缀。 */
internal fun sameDraftFile(a: File?, b: File?): Boolean {
    if (a == b) return true
    if (a == null || b == null || a.length() != b.length()) return false
    return try {
        a.inputStream().use { left ->
            b.inputStream().use { right ->
                val x = ByteArray(64 * 1024)
                val y = ByteArray(x.size)
                while (true) {
                    val n = left.read(x)
                    if (n != right.read(y)) return false
                    if (n == -1) break
                    if (!java.util.Arrays.equals(x, 0, n, y, 0, n)) return false
                }
                true
            }
        }
    } catch (_: java.io.IOException) {
        false
    }
}

/** 图、视频仍由浮页管理。景深文件在同一文件系统内暂存，只有点完成才转正。 */
internal class RasterDepthDraft {
    private val folder = ".depth-" + UUID.randomUUID()
    private val edits = java.util.Collections.synchronizedMap(mutableMapOf<File, File?>())

    // null 是明确删除，只有没有记录时才回落到正式文件。
    fun resolve(file: File): File? = if (file in edits) edits[file] else file.takeIf { it.isFile }

    fun writeSubject(group: RasterGroup, name: String, write: (File) -> Boolean): Boolean {
        val dst = group.subjectFileOf(name)
        val temp = File(File(group.dir, folder), name + ".tmp")
        temp.parentFile?.mkdirs()
        val staged = File(temp.parentFile, dst.name)
        if (!write(temp) || !temp.renameTo(staged)) {
            temp.delete()
            return false
        }
        edits[dst] = staged
        return true
    }

    private fun remove(files: List<File>): Boolean {
        val existed = files.any { resolve(it) != null }
        files.forEach { edits[it] = null }
        return existed
    }

    fun deleteSubject(group: RasterGroup, name: String) =
        remove(listOf(group.subjectFileOf(name), File(group.dir, "$name.mask.png")))

    private fun videoFiles(group: RasterGroup, video: String) =
        listOfNotNull(group.depthFileOf(video), group.alphaFileOf(video), group.alphaIndexFileOf(video))

    fun deleteVideo(group: RasterGroup, video: String) = remove(videoFiles(group, video))

    fun videoOutput(group: RasterGroup): RasterGroup =
        group.copy(dir = File(group.dir, folder).also { it.mkdirs() })

    fun recordVideo(group: RasterGroup, video: String, output: RasterGroup) {
        for (file in videoFiles(group, video)) {
            edits[file] = File(output.dir, file.name).takeIf { it.isFile }
        }
    }

    fun hasChanges(
        group: RasterGroup, names: List<String>, original: List<String>, video: String?, previous: String?,
    ): Boolean {
        if (names.size != original.size) return true
        for (i in names.indices) {
            val name = names[i]
            val old = original[i]
            if (!sameDraftFile(group.fileOf(name), group.fileOf(old))) return true
            val subject = group.subjectFileOf(old)
            if (!sameDraftFile(resolve(group.subjectFileOf(name)), subject.takeIf { it.isFile })) return true
            val mask = File(group.dir, "$old.mask.png")
            if (!sameDraftFile(resolve(File(group.dir, "$name.mask.png")), mask.takeIf { it.isFile })) return true
        }
        if (!sameDraftFile(video?.let(group::fileOf), previous?.let(group::fileOf))) return true
        if (video != null && previous != null) {
            val now = videoFiles(group, video)
            val before = videoFiles(group, previous)
            for (i in now.indices) {
                if (!sameDraftFile(resolve(now[i]), before[i].takeIf { it.isFile })) return true
            }
        }
        return false
    }

    fun commit(group: RasterGroup, names: List<String>, video: String?): Boolean {
        val keep = if (video != null) videoFiles(group, video) else names.flatMap {
            listOf(group.subjectFileOf(it), File(group.dir, "$it.mask.png"))
        }
        for (target in keep) {
            if (target !in edits) continue
            val staged = edits[target]
            if (staged == null) {
                if (target.exists() && !target.delete()) return false
            } else if (!staged.renameTo(target)) return false
            edits.remove(target)
        }
        return true
    }

    fun clear(group: RasterGroup) {
        val dir = File(group.dir, folder)
        dir.listFiles()?.forEach { it.delete() }
        dir.delete()
        edits.clear()
    }
}
