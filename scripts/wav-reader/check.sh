#!/bin/sh
# Linux/JDK and local git history; KOTLINC/KOTLIN may override Kotlin launchers.
set -eu
cd "$(dirname "$0")/../.."
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
j=app/src/main/java/app/smallthingz/reverb
baseline=aea3a95f6cf485118bfb65a18b1f6b993538760c
git show "$baseline:$j/RecordingWaveform.kt" >"$d/wave"
git show "$baseline:$j/RecordingFiles.kt" >"$d/files"
cat >"$d/Host.kt" <<'KOTLIN'
package app.smallthingz.reverb
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
enum class PcmSampleFormat(val bytesPerSample: Int, val storageCode: Int) {
    PCM_8(1, 1), PCM_16(2, 2), PCM_FLOAT(4, 3);
    companion object {
        fun fromStorageCode(code: Int) = entries.firstOrNull { it.storageCode == code }
    }
}
KOTLIN
sed -n '/^internal data class WavPcmLayout(/,/^}/p; /^internal class InvalidWavStructureException/p;
    /^internal fun requireReadAt(/,/^internal fun readFlacPcm16Range(/{ /^internal fun readFlacPcm16Range(/!p; }' "$j/RecordingWaveform.kt" >>"$d/Host.kt"
grep "^internal fun readWavPcmLayout" "$j/RecordingWaveform.kt" >>"$d/Host.kt"
sed -n '/^private object WavHeader {/,/^internal interface WavSeekableOutput/{ /^internal interface WavSeekableOutput/!p; }'     "$j/WavAudioFileWriter.kt" >>"$d/Host.kt"
grep '^internal const val FILE_COPY_BUFFER_BYTES' "$j/RecordingFiles.kt" >>"$d/Host.kt"
sed -n '/^internal fun InputStream.readFully(/,$p' "$j/RecordingFiles.kt" >>"$d/Host.kt"
cat >"$d/Oracle.kt" <<'KOTLIN'
package oracle
import app.smallthingz.reverb.*
import java.io.InputStream
import java.nio.channels.FileChannel
internal fun recovered(input: InputStream): Pair<Long, Long>? =
    readCompleteWavStreamStructure(input)?.let { Pair(it.durationMillis, it.byteCount) }
KOTLIN
sed -n '/^internal fun readWavPcmLayout(/,/^}/p;
    /^private fun ByteArray.asciiEquals(/,/^internal fun readFlacPcm16Range(/{ /^internal fun readFlacPcm16Range(/!p; }' "$d/wave" >>"$d/Oracle.kt"
sed -n '/^private data class WavStreamStructure(/,$p' "$d/files" | sed "s/littleEndianInt/streamLittleEndianInt/g" >>"$d/Oracle.kt"
"${KOTLINC:-kotlinc}" "$d/Host.kt" "$d/Oracle.kt" "$j/WavReader.kt" scripts/wav-reader/Compare.kt -d "$d/classes"
scripts/build-host-jni.sh "$d"
export LD_LIBRARY_PATH="$d"
"${KOTLIN:-kotlin}" -classpath "$d/classes" app.smallthingz.reverb.CompareKt
