package dev.mutakt.runner

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinDef.DWORD
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import java.io.File
import java.nio.file.Path

/**
 * 링크를 따라가지 않고 Windows 파일을 다루는 기능. 모든 호출은 `FILE_FLAG_OPEN_REPARSE_POINT`로 연 핸들을 써서
 * 링크(심볼릭 링크·junction)면 링크 자체를 다룸.
 *
 * - [deleteIgnoringReadOnly]: 읽기 전용 속성은 이름이 아니라 파일에 붙음. 하드 링크 쪽에서 속성을 풀면 바깥 원본도
 *   쓸 수 있게 되어, 속성을 풀지 않고 `FILE_DISPOSITION_FLAG_IGNORE_READONLY_ATTRIBUTE`로 이름만 지움
 *   (Windows 10 1809 이상, 그 삭제를 지원하는 파일 시스템).
 * - [fileId]: 지운 뒤 같은 이름으로 다시 만든 것과 가려낼 수 있는 식별자. 만든 시각은 NTFS의 터널링으로 이어받을 수
 *   있어 쓰지 않음.
 */
internal object WindowsFiles {
    private const val FILE_STANDARD_INFO = 1
    private const val FILE_ID_INFO = 18
    private const val FILE_DISPOSITION_INFO_EX = 21
    private const val FLAG_DELETE = 0x1
    private const val FLAG_POSIX_SEMANTICS = 0x2
    private const val FLAG_IGNORE_READONLY_ATTRIBUTE = 0x10
    private const val SHARE_ALL = WinNT.FILE_SHARE_READ or WinNT.FILE_SHARE_WRITE or WinNT.FILE_SHARE_DELETE
    private const val OPEN_ENTRY_ITSELF = WinNT.FILE_FLAG_OPEN_REPARSE_POINT or WinNT.FILE_FLAG_BACKUP_SEMANTICS

    /**
     * 파일 ID를 읽어 추가 식별자로 쓰는 파일 시스템. ID만으로 소유권을 판단하지 않고 생성 시각과 소유 토큰도 대조함.
     * FAT·exFAT의 ID는 디렉터리 안의 위치로 정해져 같은 자리에 다시 만들면 같아질 수 있어 넣지 않음.
     */
    private val STABLE_ID_FILE_SYSTEMS = setOf("NTFS", "ReFS")

    val available: Boolean = Platform.isWindows()

    private interface VolumeInformation : StdCallLibrary {
        @Suppress("FunctionName")
        fun GetVolumeInformationByHandleW(
            file: WinNT.HANDLE, volumeName: CharArray?, volumeNameSize: Int, serialNumber: IntByReference?,
            maxComponentLength: IntByReference?, fileSystemFlags: IntByReference?, fileSystemName: CharArray, fileSystemNameSize: Int,
        ): Boolean
    }

    private val volumeInformation: VolumeInformation? by lazy {
        if (available) runCatching { Native.load("kernel32", VolumeInformation::class.java) }.getOrNull() else null
    }

    /** [path]의 이름을 읽기 전용 속성을 바꾸지 않고 지움. 지원하지 않는 Windows·파일 시스템이거나 실패하면 거짓. */
    fun deleteIgnoringReadOnly(path: Path): Boolean = withHandle(path, WinNT.DELETE) { handle ->
        Memory(4).use { info ->
            info.setInt(0, FLAG_DELETE or FLAG_POSIX_SEMANTICS or FLAG_IGNORE_READONLY_ATTRIBUTE)
            Kernel32.INSTANCE.SetFileInformationByHandle(handle, FILE_DISPOSITION_INFO_EX, info, DWORD(4))
        }
    } ?: false

    /** [path]가 가리키는 파일의 하드 링크 수. 읽지 못하면 null. */
    fun linkCount(path: Path): Int? = withHandle(path, WinNT.FILE_READ_ATTRIBUTES) { handle ->
        // FILE_STANDARD_INFO: AllocationSize(8) · EndOfFile(8) · NumberOfLinks(4) · DeletePending(1) · Directory(1)
        Memory(24).use { info ->
            if (Kernel32.INSTANCE.GetFileInformationByHandleEx(handle, FILE_STANDARD_INFO, info, DWORD(24))) info.getInt(16)
            else null
        }
    }

    /**
     * [path]의 볼륨 일련번호와 128비트 파일 ID(`FILE_ID_INFO`)를 16진수로 적은 것. [STABLE_ID_FILE_SYSTEMS]가 아니거나
     * 읽지 못하면 null. 그때 부르는 쪽은 이 항목을 같은 것으로 확인할 수 없다고 보아야 함.
     */
    fun fileId(path: Path): String? = withHandle(path, WinNT.FILE_READ_ATTRIBUTES) { handle ->
        val fileSystem = CharArray(MAX_FILE_SYSTEM_NAME)
        val volume = volumeInformation ?: return@withHandle null
        if (!volume.GetVolumeInformationByHandleW(handle, null, 0, null, null, null, fileSystem, fileSystem.size)) return@withHandle null
        if (Native.toString(fileSystem) !in STABLE_ID_FILE_SYSTEMS) return@withHandle null
        // FILE_ID_INFO: VolumeSerialNumber(ULONGLONG, 8) · FileId(FILE_ID_128, 16)
        Memory(24).use { info ->
            if (!Kernel32.INSTANCE.GetFileInformationByHandleEx(handle, FILE_ID_INFO, info, DWORD(24))) null
            else formatFileId(info.getByteArray(0, 24))
        }
    }

    /** FILE_ID_INFO의 앞 8바이트는 볼륨 번호임. 뒤 16바이트의 파일 ID가 전부 0이면 식별에 쓸 수 없음. */
    internal fun formatFileId(info: ByteArray): String? =
        info.joinToString("") { "%02x".format(it) }.takeUnless { id -> id.substring(16).all { it == '0' } }

    private const val MAX_FILE_SYSTEM_NAME = 261

    private fun <T> withHandle(path: Path, access: Int, action: (WinNT.HANDLE) -> T?): T? {
        if (!available) return null
        val name = launcherPath(File(path.toString()))
        val handle = Kernel32.INSTANCE.CreateFile(name, access, SHARE_ALL, null, WinNT.OPEN_EXISTING, OPEN_ENTRY_ITSELF, null)
        if (handle == null || handle == WinBase.INVALID_HANDLE_VALUE) return null
        return try {
            action(handle)
        } finally {
            Kernel32.INSTANCE.CloseHandle(handle)
        }
    }
}
