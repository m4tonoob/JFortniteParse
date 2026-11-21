package me.fungames.jfortniteparse.ue4.assets.exports

import me.fungames.jfortniteparse.ue4.assets.reader.FAssetArchive

class UFont : UObject() {
    lateinit var charRemap: MutableMap<UShort, UShort>

    override fun deserialize(Ar: FAssetArchive, validPos: Int) {
        super.deserialize(Ar, validPos)
        charRemap = Ar.readTMap { Ar.readUInt16() to Ar.readUInt16() }
    }
}
