package me.fungames.jfortniteparse.ue4.versions

import me.fungames.jfortniteparse.ue4.objects.core.misc.FGuid
import me.fungames.jfortniteparse.ue4.reader.FArchive

// Custom serialization version for changes made in the //UE5/Special-Project stream.
object FUE5SpecialProjectStreamObjectVersion {
    // Before any version changes were made.
    const val BeforeCustomVersionWasAdded = 0

    // Cooked scene components with computed bounds serialize them.
    const val SerializeSceneComponentStaticBounds = 2

    // Cooked actors serialize their label.
    const val SerializeActorLabelInCookedBuilds = 4

    const val StripMorphTargetSourceDataForCookedBuilds = 8

    // -----<new versions can be added above this line>-------------------------------------------------
    const val VersionPlusOne = 10
    const val LatestVersion = VersionPlusOne - 1

    @JvmField val GUID = FGuid(0x59DA5D52u, 0x12324948u, 0xB8785978u, 0x70B8E98Bu)

    @JvmStatic
    fun get(Ar: FArchive): Int {
        val ver = Ar.customVer(GUID)
        if (ver >= 0) {
            return ver
        }
        val game = Ar.game
        return when {
            game < GAME_UE5(0) -> BeforeCustomVersionWasAdded
            game < GAME_UE5(6) -> StripMorphTargetSourceDataForCookedBuilds
            else -> LatestVersion
        }
    }
}
