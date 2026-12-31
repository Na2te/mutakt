package dev.mutakt.testing

import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.AccessMode
import java.nio.file.CopyOption
import java.nio.file.DirectoryStream
import java.nio.file.FileSystem
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileAttributeView
import java.nio.file.spi.FileSystemProvider

/** Simulate short transfers and I/O failures on one path, keeping the file handles and locks real. */
internal class FileOperations(
    private val maxRead: Int = Int.MAX_VALUE,
    private val maxWrite: Int = Int.MAX_VALUE,
    private val beforeOpen: (Set<OpenOption>) -> Unit = {},
    private val beforeForce: () -> Unit = {},
    private val beforeStat: () -> Unit = {},
    private val afterClose: () -> Unit = {},
) {
    fun file(target: File): File = object : File(target.absolutePath) {
        override fun toPath() = path(target.toPath())
    }

    /** Only this path uses the test provider. Parents, siblings and the default file system are unchanged. */
    fun path(target: Path): Path {
        val real = target.toAbsolutePath().normalize()
        val provider = Provider(real)
        val fs = object : FileSystem() {
            val host = real.fileSystem
            override fun provider() = provider
            override fun close() = Unit
            override fun isOpen() = host.isOpen
            override fun isReadOnly() = host.isReadOnly
            override fun getSeparator() = host.separator
            override fun getRootDirectories() = host.rootDirectories
            override fun getFileStores() = host.fileStores
            override fun supportedFileAttributeViews() = host.supportedFileAttributeViews()
            override fun getPath(first: String, vararg more: String) = host.getPath(first, *more)
            override fun getPathMatcher(pattern: String) = host.getPathMatcher(pattern)
            override fun getUserPrincipalLookupService() = host.userPrincipalLookupService
            override fun newWatchService() = host.newWatchService()
        }
        return object : Path by real {
            override fun getFileSystem() = fs
            override fun toAbsolutePath() = this
            override fun normalize() = this
            override fun toString() = real.toString()
        }
    }

    private inner class Provider(val real: Path) : FileSystemProvider() {
        val host = real.fileSystem.provider()
        override fun getScheme() = host.scheme
        override fun newFileSystem(uri: URI, env: Map<String, *>) = throw UnsupportedOperationException()
        override fun getFileSystem(uri: URI) = real.fileSystem
        override fun getPath(uri: URI) = host.getPath(uri)
        override fun newFileChannel(path: Path, options: Set<OpenOption>, vararg attrs: FileAttribute<*>): FileChannel {
            beforeOpen(options)
            return Channel(host.newFileChannel(real, options, *attrs))
        }
        override fun newByteChannel(path: Path, options: Set<OpenOption>, vararg attrs: FileAttribute<*>) =
            host.newByteChannel(real, options, *attrs)
        override fun newDirectoryStream(dir: Path, filter: DirectoryStream.Filter<in Path>) = host.newDirectoryStream(real, filter)
        override fun createDirectory(dir: Path, vararg attrs: FileAttribute<*>) = host.createDirectory(real, *attrs)
        override fun delete(path: Path) = host.delete(real)
        override fun copy(source: Path, target: Path, vararg options: CopyOption) = host.copy(real, target, *options)
        override fun move(source: Path, target: Path, vararg options: CopyOption) = host.move(real, target, *options)
        override fun isSameFile(a: Path, b: Path) = a === b || host.isSameFile(real, b)
        override fun isHidden(path: Path) = host.isHidden(real)
        override fun getFileStore(path: Path) = host.getFileStore(real)
        override fun checkAccess(path: Path, vararg modes: AccessMode) = host.checkAccess(real, *modes)
        override fun <V : FileAttributeView> getFileAttributeView(path: Path, type: Class<V>, vararg options: LinkOption): V? =
            host.getFileAttributeView(real, type, *options)
        override fun <A : BasicFileAttributes> readAttributes(path: Path, type: Class<A>, vararg options: LinkOption): A {
            beforeStat()
            return host.readAttributes(real, type, *options)
        }
        override fun readAttributes(path: Path, attributes: String, vararg options: LinkOption) =
            host.readAttributes(real, attributes, *options)
        override fun setAttribute(path: Path, attribute: String, value: Any, vararg options: LinkOption) =
            host.setAttribute(real, attribute, value, *options)
    }

    private inner class Channel(val channel: FileChannel) : FileChannel() {
        private fun transfer(buffer: ByteBuffer, maximum: Int, operation: () -> Int): Int {
            val end = buffer.limit()
            if (buffer.remaining() > maximum) buffer.limit(buffer.position() + maximum)
            return try { operation() } finally { buffer.limit(end) }
        }
        override fun read(dst: ByteBuffer, position: Long) = transfer(dst, maxRead) { channel.read(dst, position) }
        override fun write(src: ByteBuffer, position: Long) = transfer(src, maxWrite) { channel.write(src, position) }
        override fun force(metaData: Boolean) {
            beforeForce()
            channel.force(metaData)
        }
        override fun implCloseChannel() {
            channel.close()
            afterClose()
        }
        override fun tryLock(position: Long, size: Long, shared: Boolean) = channel.tryLock(position, size, shared)
        override fun lock(position: Long, size: Long, shared: Boolean) = channel.lock(position, size, shared)
        override fun position() = channel.position()
        override fun position(newPosition: Long) = apply { channel.position(newPosition) }
        override fun size() = channel.size()
        override fun truncate(size: Long) = apply { channel.truncate(size) }
        override fun read(dst: ByteBuffer) = channel.read(dst)
        override fun write(src: ByteBuffer) = channel.write(src)
        override fun read(dsts: Array<out ByteBuffer>, offset: Int, length: Int) = channel.read(dsts, offset, length)
        override fun write(srcs: Array<out ByteBuffer>, offset: Int, length: Int) = channel.write(srcs, offset, length)
        override fun transferTo(position: Long, count: Long, target: WritableByteChannel) = channel.transferTo(position, count, target)
        override fun transferFrom(src: ReadableByteChannel, position: Long, count: Long) = channel.transferFrom(src, position, count)
        override fun map(mode: MapMode, position: Long, size: Long) = channel.map(mode, position, size)
    }
}
