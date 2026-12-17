package me.fungames.jfortniteparse.ue4.io

import me.fungames.jfortniteparse.compression.Compression
import me.fungames.jfortniteparse.encryption.aes.Aes
import me.fungames.jfortniteparse.exceptions.InvalidAesKeyException
import me.fungames.jfortniteparse.exceptions.ParserException
import me.fungames.jfortniteparse.ue4.objects.core.misc.FGuid
import me.fungames.jfortniteparse.ue4.pak.GameFile
import me.fungames.jfortniteparse.ue4.pak.PakFileReader
import me.fungames.jfortniteparse.ue4.pak.reader.FPakArchive
import me.fungames.jfortniteparse.ue4.pak.reader.FPakFileArchive
import me.fungames.jfortniteparse.ue4.reader.FArchive
import me.fungames.jfortniteparse.ue4.reader.FByteArchive
import me.fungames.jfortniteparse.ue4.versions.GAME_UE5_BASE
import me.fungames.jfortniteparse.ue4.versions.VersionContainer
import me.fungames.jfortniteparse.ue4.vfs.AbstractAesVfsReader
import me.fungames.jfortniteparse.util.align
import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * I/O store container format version
 */
enum class EIoStoreTocVersion {
    Invalid,
    Initial,
    DirectoryIndex,
    PartitionSize,
    PerfectHash,
    PerfectHashWithOverflow,
    OnDemandMetaData,
    RemovedOnDemandMetaData,
    ReplaceIoChunkHashWithIoHash,
    AddedSourceHashes,          // UE6.0 - header reserved7 became TocSourceHashCount
    ContainerEncryptionMethod,  // UE6.0 (Fortnite 42.10) - header carries EncryptionMethod + IV count; IV array follows the compression blocks
    TocPatchFlags,              // Fortnite 44.00 - Patch containers carry one flag byte per chunk
    EncryptedTocSections,       // Fortnite 44.10 - AES_CTR containers store their chunk IDs encrypted; the directory index continues that CTR stream
}

const val IO_CONTAINER_FLAG_COMPRESSED = 1 shl 0
const val IO_CONTAINER_FLAG_ENCRYPTED  = 1 shl 1
const val IO_CONTAINER_FLAG_SIGNED     = 1 shl 2
const val IO_CONTAINER_FLAG_INDEXED    = 1 shl 3
const val IO_CONTAINER_FLAG_ON_DEMAND  = 1 shl 4
const val IO_CONTAINER_FLAG_PATCH      = 1 shl 5

/**
 * I/O Store TOC header.
 */
class FIoStoreTocHeader {
    companion object {
        val TOC_MAGIC_IMG = "-==--==--==--==-"
    }

    var tocMagic = ByteArray(16)
    var version: EIoStoreTocVersion
    var reserved0: UByte
    var reserved1: UShort
    var tocHeaderSize: UInt
    var tocEntryCount: UInt
    var tocCompressedBlockEntryCount: UInt
    var tocCompressedBlockEntrySize: UInt // For sanity checking
    var compressionMethodNameCount: UInt
    var compressionMethodNameLength: UInt
    var compressionBlockSize: UInt
    var directoryIndexSize: UInt
    var partitionCount: UInt
    var containerId: FIoContainerId
    var encryptionKeyGuid: FGuid
    var containerFlags: Int //EIoContainerFlags
    /** TOC version 10+: one of the IO_ENCRYPTION_METHOD_* values (was reserved3). Derived from the flags for older TOCs. */
    var encryptionMethod: Int
    var reserved4: UShort
    var tocChunkPerfectHashSeedsCount: UInt
    var partitionSize: ULong
    var tocChunksWithoutPerfectHashCount: UInt
    /** TOC version 9+: was reserved7. */
    var tocSourceHashCount: UInt
    /** TOC version 10+: number of 12-byte IVs stored after the compression blocks (was reserved8[0]'s low half). */
    var encryptionIVCount: UInt
    /** TOC version 12+: byte size of the chunk ID section (16-byte aligned when encrypted). Was reserved8[1]. */
    var chunkIdsSize: UInt
    var reserved9: ULongArray //size: 4

    constructor(Ar: FArchive) {
        Ar.read(tocMagic)
        if (!checkMagic())
            throw ParserException("TOC header magic mismatch", Ar)
        version = EIoStoreTocVersion.values().getOrElse(Ar.read()) {
            val latest = EIoStoreTocVersion.values().last()
            PakFileReader.logger.warn("Unsupported TOC version $it, falling back to latest ($latest)")
            latest
        }
        reserved0 = Ar.readUInt8()
        reserved1 = Ar.readUInt16()
        tocHeaderSize = Ar.readUInt32()
        tocEntryCount = Ar.readUInt32()
        tocCompressedBlockEntryCount = Ar.readUInt32()
        tocCompressedBlockEntrySize = Ar.readUInt32()
        compressionMethodNameCount = Ar.readUInt32()
        compressionMethodNameLength = Ar.readUInt32()
        compressionBlockSize = Ar.readUInt32()
        directoryIndexSize = Ar.readUInt32()
        partitionCount = Ar.readUInt32()
        containerId = FIoContainerId(Ar)
        encryptionKeyGuid = FGuid(Ar)
        containerFlags = Ar.read()
        encryptionMethod = Ar.readUInt8().toInt()
        reserved4 = Ar.readUInt16()
        tocChunkPerfectHashSeedsCount = Ar.readUInt32()
        partitionSize = Ar.readUInt64()
        tocChunksWithoutPerfectHashCount = Ar.readUInt32()
        tocSourceHashCount = Ar.readUInt32()
        encryptionIVCount = Ar.readUInt32()
        chunkIdsSize = Ar.readUInt32()
        reserved9 = ULongArray(4) { Ar.readUInt64() }
        if (version < EIoStoreTocVersion.ContainerEncryptionMethod) {
            // Older TOCs left these bytes reserved (zero). The scheme is implied by the encrypted flag.
            encryptionMethod = if (containerFlags and IO_CONTAINER_FLAG_ENCRYPTED != 0) IO_ENCRYPTION_METHOD_AES else IO_ENCRYPTION_METHOD_NONE
            encryptionIVCount = 0u
        }
    }

    fun makeMagic() {
        tocMagic = TOC_MAGIC_IMG.toByteArray()
    }

    fun checkMagic() = tocMagic.contentEquals(TOC_MAGIC_IMG.toByteArray())
}

/**
 * Combined offset and length.
 */
class FIoOffsetAndLength {
    // We use 5 bytes for offset and size, this is enough to represent
    // an offset and size of 1PB
    private var offsetAndLength: UByteArray

    constructor() {
        offsetAndLength = UByteArray(5 + 5)
    }

    constructor(Ar: FArchive) {
        offsetAndLength = Ar.read(5 + 5).toUByteArray()
    }

    var offset: ULong
        get() = (offsetAndLength[4].toULong() or
                (offsetAndLength[3].toULong() shl 8) or
                (offsetAndLength[2].toULong() shl 16) or
                (offsetAndLength[1].toULong() shl 24) or
                (offsetAndLength[0].toULong() shl 32))
        set(value) {
            offsetAndLength[0] = (value shr 32).toUByte()
            offsetAndLength[1] = (value shr 24).toUByte()
            offsetAndLength[2] = (value shr 16).toUByte()
            offsetAndLength[3] = (value shr 8).toUByte()
            offsetAndLength[4] = (value shr 0).toUByte()
        }
    var length: ULong
        get() = (offsetAndLength[9].toULong() or
                (offsetAndLength[8].toULong() shl 8) or
                (offsetAndLength[7].toULong() shl 16) or
                (offsetAndLength[6].toULong() shl 24) or
                (offsetAndLength[5].toULong() shl 32))
        set(value) {
            offsetAndLength[5] = (value shr 32).toUByte()
            offsetAndLength[6] = (value shr 24).toUByte()
            offsetAndLength[7] = (value shr 16).toUByte()
            offsetAndLength[8] = (value shr 8).toUByte()
            offsetAndLength[9] = (value shr 0).toUByte()
        }
}

const val IO_STORE_TOC_ENTRY_META_FLAG_COMPRESSED = 1 shl 0
const val IO_STORE_TOC_ENTRY_META_FLAG_MEMORY_MAPPED = 1 shl 1

/**
 * TOC entry meta data
 */
class FIoStoreTocEntryMeta {
    var chunkHash: ByteArray
    var flags: UByte

    constructor(Ar: FArchive, replacedIoChunkHashWithIoHash: Boolean) {
        chunkHash = if (replacedIoChunkHashWithIoHash) Ar.read(20) else Ar.read(32)
        flags = Ar.readUInt8()
        if (replacedIoChunkHashWithIoHash)
            Ar.skip(3)
    }
}

/**
 * Compression block entry.
 */
class FIoStoreTocCompressedBlockEntry {
    companion object {
        val OFFSET_BITS = 40u
        val OFFSET_MASK = ((1L shl OFFSET_BITS.toInt()) - 1L).toULong()
        val SIZE_BITS = 24u
        val SIZE_MASK = ((1 shl SIZE_BITS.toInt()) - 1).toUInt()
        val SIZE_SHIFT = 8u
    }

    /* 5 bytes offset, 3 bytes for size / uncompressed size and 1 byte for compresseion method. */
    val data = ByteArray(5 + 3 + 3 + 1)

    constructor(Ar: FArchive) {
        Ar.read(data)
    }

    var offset: ULong
        get() {
            val offset = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).long.toULong()
            return offset and OFFSET_MASK
        }
        set(value) {
            /*val l = (value and OffsetMask).toLong()
            ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).putLong(l)*/
            throw NotImplementedError()
        }

    var compressedSize: UInt
        get() {
            val size = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).apply { position(1 * 4 /*+ 1*/) }.int.toUInt()
            return (size shr SIZE_SHIFT.toInt()) and SIZE_MASK
        }
        set(value) {
            throw NotImplementedError()
        }

    var uncompressedSize: UInt
        get() {
            val uncompressedSize = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).apply { position(2 * 4 /*+ 2*/) }.int.toUInt()
            return uncompressedSize and SIZE_MASK
        }
        set(value) {
            throw NotImplementedError()
        }

    var compressionMethodIndex: UByte
        get() {
            val index = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).apply { position(2 * 4 /*+ 2*/) }.int.toUInt()
            return (index shr SIZE_BITS.toInt()).toUByte()
        }
        set(value) {
            throw NotImplementedError()
        }
}

// class FIoStoreWriterImpl

class FIoStoreReaderImpl : AbstractAesVfsReader {
    val tocResource: FIoStoreTocResource
    private val containerFileHandles = mutableListOf<FPakArchive>()
    private var _directoryIndexReader: FIoDirectoryIndexReader? = null
    /** On-demand container data from .uondemandtoc, provides the container header */
    var onDemandContainer: FOnDemandTocContainerEntry? = null
    /** True when the data streams from the on-demand CDN; false for a linked reader backed by a local or manifest UCAS. */
    var isCdnBacked = false
    private val directoryIndexReaderLock = Object()
    val directoryIndexReader: FIoDirectoryIndexReader? get() {
        synchronized(directoryIndexReaderLock) {
            if (_directoryIndexReader != null) {
                return _directoryIndexReader
            }
            if ((tocResource.header.containerFlags and IO_CONTAINER_FLAG_INDEXED) == 0 || tocResource.directoryIndexBuffer == null) {
                return null
            }
            val decryptionKey = if (isEncrypted()) {
                aesKey ?: throw ParserException("Reading an encrypted index requires a valid encryption key")
            } else null
            val out = FIoDirectoryIndexReaderImpl(tocResource.directoryIndexBuffer!!, decryptionKey, directoryIndexIv(), tocResource.directoryIndexInitialBlock)
            tocResource.directoryIndexBuffer = null
            _directoryIndexReader = out
            return out
        }
    }
    override val hasDirectoryIndex get() = _directoryIndexReader != null || tocResource.directoryIndexBuffer != null
    private val threadBuffers = object : ThreadLocal<FThreadBuffers>() {
        override fun initialValue() = FThreadBuffers()
    }

    constructor(utocReader: FArchive, path: String, openContainerFunc: (String) -> FPakArchive, readOptions: Int) : super(path, utocReader.versions) {
        tocResource = FIoStoreTocResource(utocReader, readOptions)
        utocReader.close()
        for (partitionIndex in 0u until tocResource.header.partitionCount) {
            val containerFilePath = StringBuilder(256)
            containerFilePath.append(path)
            if (partitionIndex > 0u) {
                containerFilePath.append("_s").append(partitionIndex.toInt())
            }
            containerFilePath.append(".ucas")
            try {
                containerFileHandles.add(openContainerFunc(containerFilePath.toString()))
            } catch (e: FileNotFoundException) {
                throw FIoStatusException(EIoErrorCode.FileOpenFailed, "Failed to open IoStore container file '$containerFilePath'")
            }
        }
    }

    constructor(path: String, readOptions: Int, versions: VersionContainer = VersionContainer.DEFAULT) : super(path, versions) {
        tocResource = FIoStoreTocResource(File("$path.utoc"), readOptions)
        for (partitionIndex in 0u until tocResource.header.partitionCount) {
            val containerFilePath = StringBuilder(256)
            containerFilePath.append(path)
            if (partitionIndex > 0u) {
                containerFilePath.append("_s").append(partitionIndex.toInt())
            }
            containerFilePath.append(".ucas")
            val containerFile = File(containerFilePath.toString())
            try {
                containerFileHandles.add(FPakFileArchive(RandomAccessFile(containerFile, "r"), containerFile))
            } catch (e: FileNotFoundException) {
                throw FIoStatusException(EIoErrorCode.FileOpenFailed, "Failed to open IoStore container file '$containerFile'")
            }
        }
    }

    val containerId get() = tocResource.header.containerId
    val containerFlags get() = tocResource.header.containerFlags
    override val encryptionKeyGuid get() = tocResource.header.encryptionKeyGuid
    override fun isEncrypted() = (tocResource.header.containerFlags and IO_CONTAINER_FLAG_ENCRYPTED) != 0
    val isAesCtr get() = tocResource.header.encryptionMethod == IO_ENCRYPTION_METHOD_AES_CTR

    /**
     * The directory index's nonce (AES_CTR containers only): the runtime-block section IV when the TOC has encrypted
     * sections (the index continues the chunk ID stream, see [FIoStoreTocResource.directoryIndexInitialBlock]), else the last IV.
     */
    private fun directoryIndexIv() = when {
        !isAesCtr -> null
        tocResource.hasEncryptedTocSections -> tocResource.tocSectionsIVs[FIoStoreTocResource.RUNTIME_BLOCK_IV_INDEX]
        else -> tocResource.encryptionIVs.last()
    }

    /** Encrypted-sections containers can't resolve chunks until the chunk IDs are decrypted with the mounted key. */
    private fun ensureSectionsDecrypted() {
        if (tocResource.sectionsDecrypted) return
        // Same lock as directoryIndexReader, which consumes the index buffer this test reads.
        synchronized(directoryIndexReaderLock) {
            if (tocResource.sectionsDecrypted) return
            val key = aesKey ?: throw ParserException("Reading encrypted TOC sections requires a valid encryption key")
            // Mounting sets the key without testing it; check against the index before touching the chunk IDs.
            if (tocResource.directoryIndexBuffer != null && !testAesKey(key)) {
                throw InvalidAesKeyException("Key does not decrypt the directory index of $path")
            }
            tocResource.decryptSections(key)
        }
    }

    /** Decrypts one raw compression block in place with whichever scheme the container declares. */
    private fun decryptBlock(buffer: ByteArray, rawSize: Int, blockIndex: Int) {
        val key = aesKey ?: throw ParserException("Reading an encrypted chunk requires a valid encryption key")
        if (isAesCtr) {
            Aes.cryptCtr(buffer, 0, rawSize, key, tocResource.encryptionIVs[blockIndex].bytes)
        } else {
            Aes.decryptData(buffer, 0, rawSize, key)
        }
    }

    /**
     * The base implementation decrypts the check bytes with AES-ECB in place. A CTR container needs the directory
     * index IV, and the buffer must survive a wrong guess, so test on a copy.
     */
    override fun testAesKey(key: ByteArray): Boolean {
        if (!isEncrypted()) return true
        if (!isAesCtr) return super.testAesKey(key)
        val probe = indexCheckBytes().copyOf(min(indexCheckBytes().size, MAX_MOUNTPOINT_TEST_LENGTH))
        Aes.cryptCtr(probe, 0, probe.size, key, directoryIndexIv()!!.bytes, tocResource.directoryIndexInitialBlock)
        return isValidIndex(probe)
    }

    override fun readIndex(): List<GameFile> {
        val start = System.currentTimeMillis()
        ensureSectionsDecrypted()
        val files = mutableListOf<GameFile>()
        val directoryIndex = directoryIndexReader
        if (directoryIndex != null) {
            val exportBundleDataChunkType = (if (game >= GAME_UE5_BASE) EIoChunkType5.ExportBundleData else EIoChunkType.ExportBundleData).ordinal.toUByte()
            directoryIndex.iterateDirectoryIndex(FIoDirectoryIndexHandle.rootDirectory(), "") { filename, tocEntryIndex ->
                val chunkId = tocResource.chunkIds[tocEntryIndex.toInt()]
                if (chunkId.chunkType == exportBundleDataChunkType) {
                    files.add(GameFile(filename, pakFileName = name, ioChunkId = chunkId, ioStoreReader = this))
                }
                true
            }
            mountPoint = directoryIndex.getMountPoint()
        }

        // Print statistics
        PakFileReader.logger.info("IoStore \"{}\": {} {}, {}version {} in {}ms",
            path,
            tocResource.header.tocEntryCount,
            if (isEncrypted()) "encrypted chunks" else "chunks",
            if (tocResource.header.partitionCount > 1u) tocResource.header.partitionCount.toString() + " partitions, " else "",
            tocResource.header.version.ordinal,
            System.currentTimeMillis() - start)

        this.files = files
        return files
    }

    fun enumerateChunks(callback: (FIoStoreTocChunkInfo) -> Boolean) {
        ensureSectionsDecrypted()
        for (chunkIndex in tocResource.chunkIds.indices) {
            val chunkInfo = getTocChunkInfo(chunkIndex)
            if (!callback(chunkInfo)) {
                break
            }
        }
    }

    fun getChunkInfo(chunkId: FIoChunkId): FIoStoreTocChunkInfo {
        ensureSectionsDecrypted()
        val tocEntryIndex = tocResource.getTocEntryIndex(chunkId)
        if (tocEntryIndex != -1) {
            return getTocChunkInfo(tocEntryIndex)
        } else {
            throw FIoStatusException(EIoErrorCode.NotFound, "Not found")
        }
    }

    fun getChunkInfo(tocEntryIndex: Int): FIoStoreTocChunkInfo {
        ensureSectionsDecrypted()
        if (tocEntryIndex < tocResource.chunkIds.size) {
            return getTocChunkInfo(tocEntryIndex)
        } else {
            throw FIoStatusException(EIoErrorCode.InvalidParameter, "Invalid TocEntryIndex")
        }
    }

    override fun extractBuffer(gameFile: GameFile): ByteBuffer {
        require(gameFile.ioChunkId != null && gameFile.pakFileName == name) { "Wrong I/O store reader, required ${gameFile.pakFileName}, this is $name" }
        return ByteBuffer.wrap(read(gameFile.ioChunkId))
    }

    fun read(chunkId: FIoChunkId/*, options: FIoReadOptions = FIoReadOptions()*/): ByteArray {
        ensureSectionsDecrypted()
        val offsetAndLength = tocResource.getOffsetAndLength(chunkId)
            ?: throw FIoStatusException(EIoErrorCode.NotFound, "Unknown chunk ID")

        val exContainerFileHandles = if (concurrent) containerFileHandles.map { it.clone() } else containerFileHandles

        val threadBuffers = threadBuffers.get()
        val compressionBlockSize = tocResource.header.compressionBlockSize
        val firstBlockIndex = (offsetAndLength.offset / compressionBlockSize).toInt()
        val lastBlockIndex = ((align(offsetAndLength.offset + offsetAndLength.length, compressionBlockSize.toULong()) - 1u) / compressionBlockSize).toInt()
        var offsetInBlock = offsetAndLength.offset % compressionBlockSize
        val dst = ByteArray(offsetAndLength.length.toInt())
        var dstOff = 0uL
        var remainingSize = offsetAndLength.length
        for (blockIndex in firstBlockIndex..lastBlockIndex) {
            val compressionBlock = tocResource.compressionBlocks[blockIndex]
            val rawSize = align(compressionBlock.compressedSize, Aes.BLOCK_SIZE.toUInt())
            if (threadBuffers.compressedBuffer == null || threadBuffers.compressedBuffer!!.size.toUInt() < rawSize) {
                threadBuffers.compressedBuffer = ByteArray(rawSize.toInt())
            }
            val uncompressedSize = compressionBlock.uncompressedSize
            if (threadBuffers.uncompressedBuffer == null || threadBuffers.uncompressedBuffer!!.size.toUInt() < uncompressedSize) {
                threadBuffers.uncompressedBuffer = ByteArray(uncompressedSize.toInt())
            }
            val partitionIndex = (compressionBlock.offset / tocResource.header.partitionSize).toInt()
            val partitionOffset = (compressionBlock.offset % tocResource.header.partitionSize).toLong()
            val exAr = exContainerFileHandles[partitionIndex]
            exAr.seek(partitionOffset)
            exAr.read(threadBuffers.compressedBuffer!!, 0, rawSize.toInt())
            if (isEncrypted()) {
                decryptBlock(threadBuffers.compressedBuffer!!, rawSize.toInt(), blockIndex)
            }
            val src = if (compressionBlock.compressionMethodIndex == 0u.toUByte()) {
                threadBuffers.compressedBuffer!!
            } else {
                val compressionMethod = tocResource.compressionMethods[compressionBlock.compressionMethodIndex.toInt()]
                try {
                    Compression.uncompressMemory(compressionMethod, threadBuffers.uncompressedBuffer!!, 0, uncompressedSize.toInt(), threadBuffers.compressedBuffer!!, 0, compressionBlock.compressedSize.toInt())
                    threadBuffers.uncompressedBuffer!!
                } catch (e: Exception) {
                    throw FIoStatusException(EIoErrorCode.CorruptToc, "Failed uncompressing block", exAr, e)
                }
            }
            val sizeInBlock = min(compressionBlockSize - offsetInBlock, remainingSize)
            System.arraycopy(src, offsetInBlock.toInt(), dst, dstOff.toInt(), sizeInBlock.toInt())
            offsetInBlock = 0u
            remainingSize -= sizeInBlock
            dstOff += sizeInBlock
        }
        return dst
    }

    fun getFilenamesByBlockIndex(inBlockIndexList: List<Int>, outFileList: MutableList<String>) {
        val directoryIndex = directoryIndexReader

        directoryIndex?.iterateDirectoryIndex(FIoDirectoryIndexHandle.rootDirectory(), "") { filename, tocEntryIndex ->
            for (blockIndex in inBlockIndexList) {
                if (tocChunkContainsBlockIndex(tocEntryIndex.toInt(), blockIndex)) {
                    //if (filename !in outFileList) {
                    outFileList.add(filename)
                    //}
                    break
                }
            }

            true
        }
    }

    fun getFileNames(outFileList: MutableList<String>) {
        val directoryIndex = directoryIndexReader

        directoryIndex?.iterateDirectoryIndex(FIoDirectoryIndexHandle.rootDirectory(), "") { filename, tocEntryIndex ->
            //if (filename !in outFileList) {
            outFileList.add(filename)
            //}
            true
        }
    }

    fun tocChunkContainsBlockIndex(tocEntryIndex: Int, blockIndex: Int): Boolean {
        val offsetLength = tocResource.chunkOffsetLengths[tocEntryIndex]

        val compressionBlockSize = tocResource.header.compressionBlockSize
        val firstBlockIndex = (offsetLength.offset / compressionBlockSize).toInt()
        val lastBlockIndex = ((align(offsetLength.offset + offsetLength.length, compressionBlockSize.toULong()) - 1u) / compressionBlockSize).toInt()

        return blockIndex in firstBlockIndex..lastBlockIndex
    }

    private fun getTocChunkInfo(tocEntryIndex: Int): FIoStoreTocChunkInfo {
        check(tocResource.chunkMetas.isNotEmpty()) { "TOC was read without ChunkMetas" }
        val meta = tocResource.chunkMetas[tocEntryIndex]
        val offsetLength = tocResource.chunkOffsetLengths[tocEntryIndex]

        val bIsContainerCompressed = (tocResource.header.containerFlags and IO_CONTAINER_FLAG_COMPRESSED) != 0

        val compressionBlockSize = tocResource.header.compressionBlockSize
        val firstBlockIndex = (offsetLength.offset / compressionBlockSize).toInt()
        val lastBlockIndex = ((align(offsetLength.offset + offsetLength.length, compressionBlockSize.toULong()) - 1u) / compressionBlockSize).toInt()

        var compressedSize = 0uL
        var partitionIndex = -1
        for (blockIndex in firstBlockIndex..lastBlockIndex) {
            val compressionBlock = tocResource.compressionBlocks[blockIndex]
            compressedSize += compressionBlock.compressedSize
            if (partitionIndex < 0) {
                partitionIndex = (compressionBlock.offset / tocResource.header.partitionSize).toInt()
            }
        }

        return FIoStoreTocChunkInfo(
            id = tocResource.chunkIds[tocEntryIndex],
            hash = meta.chunkHash,
            bIsCompressed = (meta.flags.toInt() and IO_STORE_TOC_ENTRY_META_FLAG_COMPRESSED) != 0,
            bIsMemoryMapped = (meta.flags.toInt() and IO_STORE_TOC_ENTRY_META_FLAG_MEMORY_MAPPED) != 0,
            bForceUncompressed = bIsContainerCompressed && (meta.flags.toInt() and IO_STORE_TOC_ENTRY_META_FLAG_COMPRESSED) == 0,
            offset = offsetLength.offset,
            size = offsetLength.length,
            compressedSize = compressedSize,
            partitionIndex = partitionIndex
        )
    }

    override fun indexCheckBytes() = tocResource.directoryIndexBuffer ?: ByteArray(MAX_MOUNTPOINT_TEST_LENGTH)

    override fun close() {
        containerFileHandles.forEach { it.close() }
    }

    class FThreadBuffers {
        var compressedBuffer: ByteArray? = null
        var uncompressedBuffer: ByteArray? = null
    }
}

const val TOC_READ_OPTION_READ_DIRECTORY_INDEX = 1 shl 0
const val TOC_READ_OPTION_READ_TOC_META = 1 shl 1
const val TOC_READ_OPTION_READ_ALL = TOC_READ_OPTION_READ_DIRECTORY_INDEX or TOC_READ_OPTION_READ_TOC_META

/**
 * Container TOC data.
 */
class FIoStoreTocResource {
    companion object {
        const val COMPRESSION_METHOD_NAME_LEN = 32
        /** TOC version 12+: an encrypted-sections TOC stores this many section IVs; the runtime block (chunk IDs + directory index) uses the first. */
        const val ENCRYPTED_TOC_SECTION_IV_COUNT = 2
        const val RUNTIME_BLOCK_IV_INDEX = 0
    }

    var header: FIoStoreTocHeader
    var chunkIds: Array<FIoChunkId>
    var chunkOffsetLengths: Array<FIoOffsetAndLength>
    var chunkPerfectHashSeeds: Array<Int>? = null
    var chunkIndicesWithoutPerfectHash: Array<Int>? = null
    var compressionBlocks: Array<FIoStoreTocCompressedBlockEntry>
    /** AES_CTR containers: one IV per compression block, plus a final one for the directory index when indexed. Empty otherwise. */
    var encryptionIVs: Array<FIoStoreEncryptionIV> = emptyArray()
    /** Encrypted-sections TOCs only: the section IVs (see [ENCRYPTED_TOC_SECTION_IV_COUNT]). Empty otherwise. */
    var tocSectionsIVs: Array<FIoStoreEncryptionIV> = emptyArray()
    /** Encrypted-sections TOCs only: the chunk ID section as stored, until [decryptSections] replaces it with [chunkIds]. */
    @Volatile
    private var encryptedChunkIds: ByteArray? = null
    var compressionMethods: Array<String>
    //var chunkBlockSignatures: Array<ByteArray> // FSHAHash
    var chunkMetas: Array<FIoStoreTocEntryMeta>
    var directoryIndexBuffer: ByteArray? = null
    private var chunkIdToIndex: MutableMap<FIoChunkId, Int>

    constructor(tocFile: File, readOptions: Int) : this(object : FByteArchive(tocFile.readBytes()) {
        override fun printError() = super.printError() + ", file $tocFile"
    }, readOptions)

    constructor(tocBuffer: FArchive, readOptions: Int) {
        // Header
        header = FIoStoreTocHeader(tocBuffer)

        if (header.tocHeaderSize != 144u /*sizeof(FIoStoreTocHeader)*/) {
            throw FIoStatusException(EIoErrorCode.CorruptToc, "TOC header size mismatch", tocBuffer)
        }

        if (header.tocCompressedBlockEntrySize != 12u /*sizeof(FIoStoreTocCompressedBlockEntry)*/) {
            throw FIoStatusException(EIoErrorCode.CorruptToc, "TOC compressed block entry size mismatch", tocBuffer)
        }

        if (header.version < EIoStoreTocVersion.DirectoryIndex) {
            throw FIoStatusException(EIoErrorCode.CorruptToc, "Outdated TOC header version", tocBuffer)
        }

        if (header.version < EIoStoreTocVersion.PartitionSize) {
            header.partitionCount = 1u
            header.partitionSize = ULong.MAX_VALUE
        }

        // Chunk IDs
        if (hasEncryptedTocSections) {
            // Unreadable until the key arrives; decryptSections() fills chunkIds and the lookup map.
            chunkIdToIndex = hashMapOf()
            chunkIds = emptyArray()
            encryptedChunkIds = tocBuffer.read(header.chunkIdsSize.toInt())
        } else if (header.version >= EIoStoreTocVersion.PerfectHash) {
            chunkIdToIndex = hashMapOf()
            chunkIds = Array(header.tocEntryCount.toInt()) { FIoChunkId(tocBuffer) }
        } else {
            chunkIdToIndex = HashMap(header.tocEntryCount.toInt(), 1f)
            chunkIds = Array(header.tocEntryCount.toInt()) {
                val id = FIoChunkId(tocBuffer)
                chunkIdToIndex[id] = it
                id
            }
        }

        // Chunk offsets
        chunkOffsetLengths = Array(header.tocEntryCount.toInt()) { FIoOffsetAndLength(tocBuffer) }

        // Chunk perfect hash map
        var perfectHashSeedsCount = 0u
        var chunksWithoutPerfectHashCount = 0u
        if (header.version >= EIoStoreTocVersion.PerfectHashWithOverflow) {
            perfectHashSeedsCount = header.tocChunkPerfectHashSeedsCount
            chunksWithoutPerfectHashCount = header.tocChunksWithoutPerfectHashCount
        } else if (header.version >= EIoStoreTocVersion.PerfectHash) {
            perfectHashSeedsCount = header.tocChunkPerfectHashSeedsCount
        }
        if (perfectHashSeedsCount > 0u) {
            chunkPerfectHashSeeds = Array(perfectHashSeedsCount.toInt()) { tocBuffer.readInt32() }
        }
        if (chunksWithoutPerfectHashCount > 0u) {
            chunkIndicesWithoutPerfectHash = Array(chunksWithoutPerfectHashCount.toInt()) { tocBuffer.readInt32() }
            if (!hasEncryptedTocSections) indexChunksWithoutPerfectHash()
        }

        // Compression blocks
        compressionBlocks = Array(header.tocCompressedBlockEntryCount.toInt()) { FIoStoreTocCompressedBlockEntry(tocBuffer) }

        // Encryption IVs (TOC version 10+). Sits between the compression blocks and the compression method names,
        // so a TOC that lies about its count would shift everything after it — check the count first.
        // From EncryptedTocSections on, the directory index has no IV of its own.
        val directoryIndexIVCount = if (header.version < EIoStoreTocVersion.EncryptedTocSections && header.containerFlags and IO_CONTAINER_FLAG_INDEXED != 0) 1u else 0u
        val expectedIVCount = if (header.encryptionMethod == IO_ENCRYPTION_METHOD_AES_CTR) header.tocCompressedBlockEntryCount + directoryIndexIVCount else 0u
        if (header.encryptionIVCount != expectedIVCount) {
            throw FIoStatusException(EIoErrorCode.CorruptToc, "TOC has ${header.encryptionIVCount} encryption IVs but method ${header.encryptionMethod} over ${header.tocCompressedBlockEntryCount} compression blocks needs $expectedIVCount", tocBuffer)
        }
        encryptionIVs = Array(header.encryptionIVCount.toInt()) { FIoStoreEncryptionIV(tocBuffer) }
        if (hasEncryptedTocSections) {
            tocSectionsIVs = Array(ENCRYPTED_TOC_SECTION_IV_COUNT) { FIoStoreEncryptionIV(tocBuffer) }
        }

        // Compression methods
        compressionMethods = Array(header.compressionMethodNameCount.toInt() + 1) {
            if (it == 0) "None"
            else {
                val compressionMethodName = tocBuffer.read(header.compressionMethodNameLength.toInt())
                var length = 0
                while (compressionMethodName[length] != 0.toByte()) {
                    ++length
                }
                String(compressionMethodName, 0, length)
            }
        }

        // Chunk block signatures
        if (header.containerFlags and IO_CONTAINER_FLAG_SIGNED != 0) {
            val hashSize = tocBuffer.readInt32()
            /*var tocSignature = tocBuffer.read(hashSize)
            var blockSignature = tocBuffer.read(hashSize)
            chunkBlockSignatures = Array(header.tocCompressedBlockEntryCount.toInt()) { tocBuffer.read(20) }*/
            // Encrypted-sections TOCs add a third signature (over the IVs) after the block signature.
            val signatureCount = if (hasEncryptedTocSections) 3 else 2
            tocBuffer.skip(hashSize.toLong() * signatureCount + header.tocCompressedBlockEntryCount.toInt() * 20L)

            // You could verify hashes here but nah
        }/* else {
            chunkBlockSignatures = emptyArray()
        }*/

        // Per-chunk patch flags (only bit 0 = Deleted is known); unused, skipped to reach the directory index.
        if (header.version >= EIoStoreTocVersion.TocPatchFlags && header.containerFlags and IO_CONTAINER_FLAG_PATCH != 0) {
            PakFileReader.logger.warn("Patch IoStore container: patch flag placement is unverified; a failed key test or garbled file list here means it is wrong")
            tocBuffer.skip(header.tocEntryCount.toLong())
        }

        // Directory index
        if (header.containerFlags and IO_CONTAINER_FLAG_INDEXED != 0 && header.directoryIndexSize > 0u) {
            if (readOptions and TOC_READ_OPTION_READ_DIRECTORY_INDEX != 0) {
                directoryIndexBuffer = tocBuffer.read(header.directoryIndexSize.toInt())
            } else {
                tocBuffer.skip(header.directoryIndexSize.toLong())
            }
        }

        // Meta
        val replacedIoChunkHashWithIoHash = header.version >= EIoStoreTocVersion.ReplaceIoChunkHashWithIoHash
        chunkMetas = if ((readOptions and TOC_READ_OPTION_READ_TOC_META) != 0) {
            Array(header.tocEntryCount.toInt()) { FIoStoreTocEntryMeta(tocBuffer, replacedIoChunkHashWithIoHash) }
        } else {
            emptyArray()
        }

        // OnDemand
        if (header.version == EIoStoreTocVersion.OnDemandMetaData && header.containerFlags and IO_CONTAINER_FLAG_ON_DEMAND != 0)
        {
            // FIoStoreTocOnDemandChunkMeta (FIoHash) OnDemandChunkMeta;
            tocBuffer.skip(header.tocEntryCount.toLong() * 20) // sizeof(FSHAHash)
            // FIoStoreTocOnDemandCompressedBlockMeta (FIoHash) OnDemandCompressedBlockMeta;
            tocBuffer.skip(header.tocCompressedBlockEntryCount.toLong() * 20) // sizeof(FSHAHash)
        }
    }

    /** TOC version 12+ AES_CTR containers: the chunk ID section (and the directory index after it) is encrypted. */
    val hasEncryptedTocSections get() = header.version >= EIoStoreTocVersion.EncryptedTocSections
        && header.containerFlags and IO_CONTAINER_FLAG_ENCRYPTED != 0
        && header.encryptionMethod == IO_ENCRYPTION_METHOD_AES_CTR

    /** AES blocks the chunk ID section occupies; the directory index's CTR stream starts at this block. */
    val directoryIndexInitialBlock get() = if (hasEncryptedTocSections) (header.chunkIdsSize / Aes.BLOCK_SIZE.toUInt()).toInt() else 0

    /** Decrypts the chunk ID section once the key is known. A no-op for TOCs without encrypted sections. */
    @Synchronized
    fun decryptSections(key: ByteArray) {
        val encrypted = encryptedChunkIds ?: return
        if (header.chunkIdsSize % Aes.BLOCK_SIZE.toUInt() != 0u || header.chunkIdsSize < header.tocEntryCount * 12u) {
            throw FIoStatusException(EIoErrorCode.CorruptToc, "Encrypted chunk ID section is ${header.chunkIdsSize} bytes for ${header.tocEntryCount} entries")
        }
        val decrypted = encrypted.copyOf()
        Aes.cryptCtr(decrypted, 0, decrypted.size, key, tocSectionsIVs[RUNTIME_BLOCK_IV_INDEX].bytes)
        val ar = FByteArchive(decrypted)
        chunkIds = Array(header.tocEntryCount.toInt()) { FIoChunkId(ar) }
        indexChunksWithoutPerfectHash()
        // A wrong key yields chunk IDs that don't hash to their own slots; keep the encrypted copy so a right key can retry.
        if (chunkIds.indices.any { lookupTocEntryIndex(chunkIds[it]) != it }) {
            chunkIds = emptyArray()
            chunkIdToIndex.clear()
            throw InvalidAesKeyException("Key does not decrypt the TOC's chunk IDs")
        }
        encryptedChunkIds = null // written last: @Volatile publishes chunkIds and chunkIdToIndex
    }

    val sectionsDecrypted get() = encryptedChunkIds == null

    private fun indexChunksWithoutPerfectHash() {
        for (chunkIndexWithoutPerfectHash in chunkIndicesWithoutPerfectHash ?: return) {
            chunkIdToIndex[chunkIds[chunkIndexWithoutPerfectHash]] = chunkIndexWithoutPerfectHash
        }
    }

    fun getTocEntryIndex(chunkId: FIoChunkId): Int {
        check(sectionsDecrypted) { "Chunk IDs are still encrypted; decryptSections() must run first" }
        return lookupTocEntryIndex(chunkId)
    }

    private fun lookupTocEntryIndex(chunkId: FIoChunkId): Int {
        val chunkPerfectHashSeeds = chunkPerfectHashSeeds
        if (chunkPerfectHashSeeds != null) {
            val chunkCount = header.tocEntryCount
            if (chunkCount == 0u) {
                return -1
            }
            val seedCount = chunkPerfectHashSeeds.size.toUInt()
            val seedIndex = (chunkId.hashWithSeed(0) % seedCount).toUInt()
            val seed = chunkPerfectHashSeeds[seedIndex.toInt()]
            if (seed == 0) {
                return -1
            }
            val slot = if (seed < 0) {
                val seedAsIndex = (-seed - 1).toUInt()
                if (seedAsIndex < chunkCount) {
                    seedAsIndex
                } else {
                    // Entry without perfect hash
                    return chunkIdToIndex[chunkId] ?: -1
                }
            } else {
                (chunkId.hashWithSeed(seed) % chunkCount).toUInt()
            }
            if (chunkIds[slot.toInt()] == chunkId) {
                return slot.toInt()
            }
            return -1
        }
        return chunkIdToIndex[chunkId] ?: -1
    }

    fun getOffsetAndLength(chunkId: FIoChunkId): FIoOffsetAndLength? {
        val tocEntryIndex = getTocEntryIndex(chunkId)
        return if (tocEntryIndex != -1) chunkOffsetLengths[tocEntryIndex] else null
    }
}
