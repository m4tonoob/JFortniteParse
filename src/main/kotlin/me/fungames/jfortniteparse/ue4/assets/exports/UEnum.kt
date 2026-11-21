package me.fungames.jfortniteparse.ue4.assets.exports

import me.fungames.jfortniteparse.ue4.assets.reader.FAssetArchive
import me.fungames.jfortniteparse.ue4.objects.uobject.FName
import me.fungames.jfortniteparse.ue4.versions.FFortniteMainBranchObjectVersion

open class UEnum : UObject() {
    /** List of pairs of all enum names and values. */
    lateinit var names: Array<Pair<FName, Long>>

    /** How the enum was originally defined. */
    lateinit var cppForm: ECppForm

    /** The underlying enum type. */
    var underlyingType = EUnderlyingType.int64

    override fun deserialize(Ar: FAssetArchive, validPos: Int) {
        super.deserialize(Ar, validPos)
        names = Ar.readTArray { Ar.readFName() to Ar.readInt64() }
        cppForm = ECppForm.values()[Ar.read()]
        if (FFortniteMainBranchObjectVersion.get(Ar) >= FFortniteMainBranchObjectVersion.EnumUnderlyingType) {
            underlyingType = EUnderlyingType.values()[Ar.read()]
        }
    }

    enum class EUnderlyingType {
        int8,
        int16,
        int32,
        int64,
        uint8,
        uint16,
        uint32,
        uint64
    }

    /** How this enum is declared in C++, affects the internal naming of enum values */
    enum class ECppForm {
        Regular,
        Namespaced,
        EnumClass
    }
}