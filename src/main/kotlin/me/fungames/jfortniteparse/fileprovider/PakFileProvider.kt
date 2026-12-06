package me.fungames.jfortniteparse.fileprovider

import kotlinx.coroutines.*
import me.fungames.jfortniteparse.encryption.aes.Aes
import me.fungames.jfortniteparse.exceptions.InvalidAesKeyException
import me.fungames.jfortniteparse.ue4.assets.IoPackage
import me.fungames.jfortniteparse.ue4.io.*
import me.fungames.jfortniteparse.ue4.objects.core.misc.FGuid
import me.fungames.jfortniteparse.ue4.objects.uobject.FPackageId
import me.fungames.jfortniteparse.ue4.pak.GameFile
import me.fungames.jfortniteparse.ue4.reader.FByteArchive
import me.fungames.jfortniteparse.ue4.versions.GAME_UE5_BASE
import me.fungames.jfortniteparse.ue4.vfs.AbstractAesVfsReader
import me.fungames.jfortniteparse.util.printAesKey
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

abstract class PakFileProvider : AbstractFileProvider(), CoroutineScope {
    companion object {
        const val ON_DEMAND_CDN_BASE = "https://epicgames-download1.akamaized.net"
    }

    private val job = Job()
    override val coroutineContext = job + Dispatchers.IO

    protected abstract val unloadedPaks: MutableList<AbstractAesVfsReader>
    protected abstract val mountedPaks: MutableList<AbstractAesVfsReader>
    protected abstract val requiredKeys: MutableList<FGuid>
    protected abstract val keys: MutableMap<FGuid, ByteArray>
    protected val mountListeners = mutableListOf<PakMountListener>()
    open val globalPackageStore = lazy { FPackageStore(this) }
    var customEncryption: AbstractAesVfsReader.CustomEncryption? = null

    // On-demand CDN support
    protected val onDemandTocs = mutableListOf<IoChunkToc>()
    val unlinkedOnDemandContainers = mutableListOf<FOnDemandTocContainerEntry>()
    /** Directory to cache downloaded CDN chunks on disk. Set before calling processOnDemandContainers(). */
    var chunkDownloadDir: File? = null
    open fun keys(): Map<FGuid, ByteArray> = keys
    fun keysStr(): Map<FGuid, String> = keys.mapValues { it.value.printAesKey() }
    open fun requiredKeys(): List<FGuid> = requiredKeys
    open fun unloadedPaks(): List<AbstractAesVfsReader> = unloadedPaks
    open fun mountedPaks(): List<AbstractAesVfsReader> = mountedPaks
    fun submitKey(guid: FGuid, key: String) = submitKeysStr(mapOf(guid to key))
    fun submitKeysStr(keys: Map<FGuid, String>) = submitKeys(keys.mapValues { Aes.parseKey(it.value) })
    fun submitKey(guid: FGuid, key: ByteArray) = submitKeys(mapOf(guid to key))
    open fun submitKeys(keys: Map<FGuid, ByteArray>) = runBlocking { submitKeysAsync(keys).await() }

    open fun unloadedPaksByGuid(guid: FGuid) = unloadedPaks.filter { it.encryptionKeyGuid == guid }

    open fun submitKeysAsync(newKeys: Map<FGuid, ByteArray>): Deferred<Int> {
        val countNewMounts = AtomicInteger()
        val tasks = mutableListOf<Deferred<Result<AbstractAesVfsReader>>>()
        for ((guid, key) in newKeys) {
            if (guid !in requiredKeys)
                continue
            for (reader in unloadedPaksByGuid(guid)) tasks += async {
                runCatching {
                    reader.aesKey = key
                    keys[guid] = key
                    mount(reader)
                    unloadedPaks.remove(reader)
                    requiredKeys.remove(guid)
                    countNewMounts.getAndIncrement()
                    reader
                }.onFailure {
                    if (it is InvalidAesKeyException)
                        keys.remove(guid)
                    else
                        logger.warn(it) { "Uncaught exception while loading ${reader.name.substringAfterLast('/')}" }
                }
            }
        }
        return async {
            tasks.awaitAll()
            countNewMounts.get()
        }
    }

    protected open fun mount(reader: AbstractAesVfsReader) {
        // Skip file indexing for CDN-backed on-demand readers: their files would pollute the global files map.
        // Linked readers (manifest or local UCAS) are indexed like any other; they only fill paths no other reader owns.
        // The reader still gets added to mountedPaks so saveChunk() can find chunks.
        val isCdnBacked = reader is FIoStoreReaderImpl && reader.isCdnBacked
        if (!isCdnBacked) {
            val isLinked = reader is FIoStoreReaderImpl && reader.onDemandContainer != null
            fun put(key: String, gameFile: GameFile) {
                if (isLinked) files.putIfAbsent(key, gameFile) else files[key] = gameFile
            }
            val gameFiles = reader.readIndex()
            for (gameFile in gameFiles) {
                val fullPath = gameFile.path.lowercase()
                put(fullPath, gameFile)
                // Register virtual path alias for Game Feature plugin content.
                // Files indexed as "fortnitegame/plugins/gamefeatures/brcosmetics/content/ui/..."
                // also need to be findable as "brcosmetics/ui/..." (the UE virtual mount path).
                val gfMarker = "/plugins/gamefeatures/"
                val gfIdx = fullPath.indexOf(gfMarker)
                if (gfIdx >= 0) {
                    val afterGF = fullPath.substring(gfIdx + gfMarker.length) // "brcosmetics/content/ui/..."
                    val contentIdx = afterGF.indexOf("/content/")
                    if (contentIdx >= 0) {
                        val featureName = afterGF.substring(0, contentIdx) // "brcosmetics"
                        val remainder = afterGF.substring(contentIdx + "/content".length) // "/ui/..."
                        val virtualPath = featureName + remainder // "brcosmetics/ui/..."
                        put(virtualPath, gameFile)
                    }
                }
            }
        }
        mountedPaks.add(reader)
        if (reader is FIoStoreReaderImpl) {
            if (reader.name == "global") {
                globalDataLoaded = true
            }
            if (globalPackageStore.isInitialized()) {
                globalPackageStore.value.onContainerMounted(reader)
            }
        }
        mountListeners.forEach { it.onMount(reader) }
    }

    /**
     * Registers a parsed on-demand TOC. Call this for each .uondemandtoc/.iochunktoc file found.
     * After registering all TOCs, call processOnDemandContainers() to link and mount them.
     */
    fun registerOnDemandToc(toc: IoChunkToc) {
        onDemandTocs.add(toc)
        logger.info("Loaded on-demand TOC with ${toc.containers.size} containers")
        logger.info("  chunksDirectory='${toc.header.chunksDirectory}' compression='${toc.header.compressionFormat}' version=${toc.header.version}")
        if (toc.meta != null) logger.info("  buildVersion='${toc.meta!!.buildVersion}' platform='${toc.meta!!.targetPlatform}'")
        for (c in toc.containers) {
            if (c.entries.isNotEmpty()) {
                val sample = c.entries[0]
                val hashHex = sample.hash.joinToString("") { "%02x".format(it) }
                logger.info("  container '${c.containerName}': sample entry hash=$hashHex chunkId=${sample.chunkId} rawSize=${sample.rawSize} encodedSize=${sample.encodedSize}")
            }
        }
    }

    /** When false, skip creating CDN-backed readers for on-demand containers that didn't link to a local reader
     * (e.g. install-on-demand `iad` containers whose chunks aren't on the on-demand CDN). Their data is expected
     * to be provided by another mounted source instead (e.g. the FortniteContentBuilds content build). */
    var mountUnlinkedOnDemandReaders = true

    /**
     * Links on-demand TOC containers to IoStore readers, then creates CDN-backed
     * readers for any unlinked containers. Call after all TOCs are registered and
     * all local paks/IoStores have been scanned.
     */
    fun processOnDemandContainers() {
        linkOnDemandContainers()
        mountOnDemandReaders()
    }

    private fun linkOnDemandContainers() {
        if (onDemandTocs.isEmpty()) return

        val ioStoreReaders = unloadedPaks.filterIsInstance<FIoStoreReaderImpl>()
        logger.info("On-demand linking: ${ioStoreReaders.size} IoStore readers, ${onDemandTocs.size} TOC files")
        var linked = 0
        for (toc in onDemandTocs) {
            for (containerEntry in toc.containers) {
                logger.info("On-demand container '${containerEntry.containerName}': header=${containerEntry.header.size} bytes, entries=${containerEntry.entries.size}")
                if (containerEntry.header.isEmpty()) {
                    logger.warn("Skipping container '${containerEntry.containerName}' — header is empty")
                    continue
                }
                val reader = ioStoreReaders.firstOrNull { reader ->
                    val readerName = reader.name.substringAfterLast('/').substringAfterLast('\\')
                    readerName.equals(containerEntry.containerName, ignoreCase = true)
                }
                if (reader != null) {
                    reader.onDemandContainer = containerEntry
                    linked++
                    logger.info("Linked '${containerEntry.containerName}' to reader '${reader.name}' (header=${containerEntry.header.size} bytes)")
                } else {
                    if (containerEntry.header.isNotEmpty()) {
                        unlinkedOnDemandContainers.add(containerEntry)
                        logger.info("Stored unlinked on-demand container '${containerEntry.containerName}' (header=${containerEntry.header.size} bytes) for standalone header loading")
                    } else {
                        logger.warn("No IoStore reader found for on-demand container '${containerEntry.containerName}'")
                    }
                }
            }
        }
        logger.info("On-demand linking complete: $linked containers linked")
    }

    private fun mountOnDemandReaders() {
        if (!mountUnlinkedOnDemandReaders) {
            if (unlinkedOnDemandContainers.isNotEmpty()) logger.info("Skipping ${unlinkedOnDemandContainers.size} unlinked on-demand container(s) (mountUnlinkedOnDemandReaders=false)")
            return
        }
        if (unlinkedOnDemandContainers.isEmpty()) return

        val toRemove = mutableListOf<FOnDemandTocContainerEntry>()

        for (toc in onDemandTocs) {
            for (container in toc.containers) {
                if (container !in unlinkedOnDemandContainers) continue
                if (container.entries.isEmpty()) continue

                val utocHashHex = container.utocHash.joinToString("") { "%02x".format(it) }

                // Try loading UTOC from disk cache first, download from CDN if not cached
                val utocCacheFile = chunkDownloadDir?.let { File(it, "$utocHashHex.utoc") }
                val utocBytes: ByteArray
                try {
                    val cached = utocCacheFile?.takeIf { it.exists() }?.readBytes()
                    if (cached != null) {
                        utocBytes = cached
                        logger.info("Loaded on-demand UTOC for '${container.containerName}' from disk cache (${utocBytes.size} bytes)")
                    } else {
                        val utocUrl = "$ON_DEMAND_CDN_BASE/${toc.header.chunksDirectory}/$utocHashHex.utoc"
                        logger.info("Downloading on-demand UTOC for '${container.containerName}' from CDN...")
                        utocBytes = fetchUrl(utocUrl)
                        logger.info("Downloaded UTOC for '${container.containerName}': ${utocBytes.size} bytes")
                        if (utocCacheFile != null) {
                            utocCacheFile.parentFile?.mkdirs()
                            utocCacheFile.writeBytes(utocBytes)
                        }
                    }
                } catch (e: Exception) {
                    logger.error("Failed to load UTOC for '${container.containerName}': ${e.message}")
                    continue
                }

                try {
                    val mappings = buildCdnMappings(utocBytes, container.entries)
                    val utocArchive = FByteArchive(utocBytes, versions)
                    val cache = ConcurrentHashMap<String, ByteArray>()
                    val path = "on-demand/${container.containerName}"

                    val reader = FIoStoreReaderImpl(utocArchive, path, { _ ->
                        OnDemandPakArchive(mappings, ON_DEMAND_CDN_BASE, toc.header.chunksDirectory, cache, chunkDownloadDir)
                    }, ioStoreTocReadOptions)

                    reader.customEncryption = customEncryption
                    reader.onDemandContainer = container
                    reader.isCdnBacked = true

                    if (reader.isEncrypted()) {
                        if (reader.encryptionKeyGuid !in requiredKeys) requiredKeys.add(reader.encryptionKeyGuid)
                        unloadedPaks.add(reader)
                    } else {
                        mountedPaks.add(reader)
                    }
                    toRemove.add(container)

                    logger.info("Created on-demand IoStore reader for '${container.containerName}': ${mappings.size} CDN chunks, encrypted=${reader.isEncrypted()}")
                } catch (e: Exception) {
                    logger.error("Failed to create on-demand reader for '${container.containerName}': ${e.message}")
                }
            }
        }

        unlinkedOnDemandContainers.removeAll(toRemove)
    }

    private fun buildCdnMappings(utocBytes: ByteArray, entries: Array<FOnDemandTocEntry>): List<CdnChunkMapping> {
        // Read TOC metas: the CDN .iochunk for each chunk is named by the per-chunk content hash
        // (FIoHash) stored in the utoc's chunkMetas — NOT the on-demand TOC entry hash, whose
        // record layout changed in Fortnite 41.00 and no longer carries the 20-byte chunk hash.
        val ar = FByteArchive(utocBytes, versions)
        val tocResource = FIoStoreTocResource(ar, TOC_READ_OPTION_READ_TOC_META)

        val compressionBlockSize = tocResource.header.compressionBlockSize
        val mappings = mutableListOf<CdnChunkMapping>()

        for (entry in entries) {
            val tocEntryIndex = tocResource.getTocEntryIndex(entry.chunkId)
            if (tocEntryIndex == -1) continue

            val meta = tocResource.chunkMetas.getOrNull(tocEntryIndex) ?: continue

            val offsetAndLength = tocResource.chunkOffsetLengths[tocEntryIndex]
            val firstBlockIndex = (offsetAndLength.offset / compressionBlockSize).toInt()
            val ucasStartOffset = tocResource.compressionBlocks[firstBlockIndex].offset.toLong()

            val hashHex = meta.chunkHash.joinToString("") { "%02x".format(it) }
            mappings.add(CdnChunkMapping(ucasStartOffset, hashHex))
        }

        mappings.sortBy { it.ucasStartOffset }
        return mappings
    }

    protected fun fetchUrl(url: String): ByteArray {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 30_000
        try {
            if (connection.responseCode != 200) {
                throw FIoStatusException(EIoErrorCode.ReadError,
                    "CDN download failed: HTTP ${connection.responseCode} for $url")
            }
            return connection.inputStream.readBytes()
        } finally {
            connection.disconnect()
        }
    }

    override fun loadGameFile(packageId: FPackageId): IoPackage? = runCatching {
        val storeEntry = globalPackageStore.value.findStoreEntry(packageId)
            ?: return null
        val chunkType = if (game >= GAME_UE5_BASE) EIoChunkType5.ExportBundleData else EIoChunkType.ExportBundleData
        val chunkId = FIoChunkId(packageId.value(), 0u, chunkType)
        val ioBuffer = saveChunk(chunkId)
        return IoPackage(ioBuffer, packageId, storeEntry, globalPackageStore.value, this, versions)
    }.onFailure { logger.error(it) { "Failed to load package with id 0x%016X".format(packageId.value().toLong()) } }.getOrNull()

    override fun saveGameFile(filePath: String): ByteArray? {
        val path = fixPath(filePath)
        val gameFile = findGameFile(path)
        return gameFile?.let { saveGameFile(it) }
    }

    override fun saveGameFile(file: GameFile): ByteArray {
        if (file.ioChunkId != null && file.ioStoreReader != null)
            return file.ioStoreReader.read(file.ioChunkId)
        val reader = mountedPaks.firstOrNull { it.name == file.pakFileName } ?: throw IllegalArgumentException("Couldn't find any possible pak file readers")
        return reader.extract(file)
    }

    override fun saveChunk(chunkId: FIoChunkId): ByteArray {
        // Try local readers first (fast disk reads), then CDN-only readers as fallback.
        // Linked on-demand readers (onDemandContainer set but local UCAS) are treated as local.
        for (reader in mountedPaks) {
            if (reader !is FIoStoreReaderImpl) continue
            if (reader.name.startsWith("on-demand/")) continue
            try {
                return reader.read(chunkId)
            } catch (e: FIoStatusException) {
                if (e.status.errorCode != EIoErrorCode.NotFound) {
                    throw e
                }
            }
        }
        // Fallback: try CDN-only readers
        for (reader in mountedPaks) {
            if (reader !is FIoStoreReaderImpl) continue
            if (!reader.name.startsWith("on-demand/")) continue
            try {
                return reader.read(chunkId)
            } catch (e: FIoStatusException) {
                if (e.status.errorCode != EIoErrorCode.NotFound) {
                    throw e
                }
            }
        }
        throw IllegalArgumentException("Couldn't find any possible I/O store readers")
    }

    fun addOnMountListener(listener: PakMountListener) {
        mountListeners.add(listener)
    }

    fun removeOnMountListener(listener: PakMountListener) {
        mountListeners.remove(listener)
    }

    fun interface PakMountListener {
        fun onMount(reader: AbstractAesVfsReader)
    }
}