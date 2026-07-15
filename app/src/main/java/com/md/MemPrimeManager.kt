package com.md

import android.util.Log
import com.md.modesetters.TtsSpeaker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.EncryptionMethod
import java.io.*
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object MemPrimeManager {

    private fun convertToZipDir(absoluteDir: File) : String {
        val relativeDir = absoluteDir.path.replaceBefore(
                "com.md.MemoryPrime", "")
        return "$relativeDir/"
    }

    private fun convertToZipFile(absoluteFile: File) : String {
        return absoluteFile.path.replaceBefore("com.md.MemoryPrime", "")
    }

    /**
     * Writes a zip file with the given files and directories. Write to the given [dest].
     *
     * When [password] is non-null the zip entries are AES-256 encrypted (standard
     * password-protected zip, readable by zip4j and desktop tools like 7-Zip).
     *
     * @return Whether the write was successfully completed.
     */
    fun zip(
        files: List<File>,
        dirs: List<File>,
        dest: FileOutputStream,
        password: String? = null
    ) : Boolean {
        if (password != null) {
            return zipEncrypted(files, dirs, dest, password)
        }
        try {

            val out = ZipOutputStream(BufferedOutputStream(dest))

            dirs.forEach {
                out.putNextEntry(ZipEntry(convertToZipDir(it)))
            }

            var fileCount = 0
            val data = ByteArray(BUFFER)
            val size = files.size
            files.forEach { file ->
                try {
                    println("zipping $file")
                    val fi = FileInputStream(file)
                    val origin = BufferedInputStream(fi, BUFFER)
                    val entry = ZipEntry(convertToZipFile(file))
                    out.putNextEntry(entry)
                    while (true) {
                        val count = origin.read(data, 0, BUFFER)
                        if (count == -1) {
                            break
                        }
                        out.write(data, 0, count)
                    }
                    origin.close()

                    fileCount++
                } catch (e: FileNotFoundException){
                    Log.e("Compress", "failed to open " + e)

                    GlobalScope.launch(Dispatchers.Main) {
                        TtsSpeaker.speak("error backing up" + file)
                    }

                }
            }
            out.flush()
            out.close()
            return true
        } catch (e: Exception) {
            Log.e("Compress", "failed to open " + e)
            GlobalScope.launch(Dispatchers.Main) {
                TtsSpeaker.speak("error backing up: $e")
            }
            return false
        }
    }

    /** AES-256 variant of [zip] using zip4j. */
    private fun zipEncrypted(
        files: List<File>,
        dirs: List<File>,
        dest: FileOutputStream,
        password: String
    ): Boolean {
        try {
            val out = net.lingala.zip4j.io.outputstream.ZipOutputStream(
                BufferedOutputStream(dest), password.toCharArray()
            )

            dirs.forEach {
                // Directory entries have no content, so they are not encrypted.
                val dirParams = ZipParameters()
                dirParams.fileNameInZip = convertToZipDir(it)
                out.putNextEntry(dirParams)
                out.closeEntry()
            }

            val data = ByteArray(BUFFER)
            files.forEach { file ->
                try {
                    println("zipping encrypted $file")
                    val params = ZipParameters()
                    params.isEncryptFiles = true
                    params.encryptionMethod = EncryptionMethod.AES
                    params.aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                    params.fileNameInZip = convertToZipFile(file)
                    out.putNextEntry(params)
                    BufferedInputStream(FileInputStream(file), BUFFER).use { origin ->
                        while (true) {
                            val count = origin.read(data, 0, BUFFER)
                            if (count == -1) {
                                break
                            }
                            out.write(data, 0, count)
                        }
                    }
                    out.closeEntry()
                } catch (e: FileNotFoundException) {
                    Log.e("Compress", "failed to open " + e)
                    GlobalScope.launch(Dispatchers.Main) {
                        TtsSpeaker.speak("error backing up" + file)
                    }
                }
            }
            out.close()
            return true
        } catch (e: Exception) {
            Log.e("Compress", "failed to write encrypted zip " + e)
            GlobalScope.launch(Dispatchers.Main) {
                TtsSpeaker.speak("error backing up: $e")
            }
            return false
        }
    }

    const val BUFFER = 800000
}