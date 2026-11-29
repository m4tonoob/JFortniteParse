package me.fungames.jfortniteparse.ue4.versions

import me.fungames.jfortniteparse.ue4.objects.core.misc.FGuid
import me.fungames.jfortniteparse.ue4.reader.FArchive

// Custom serialization version for changes made in the //Fortnite/Release stream.
object FFortniteReleaseBranchCustomObjectVersion {
    // Before any version changes were made.
    const val BeforeCustomVersionWasAdded = 0
    const val DisableLevelset_v14_10 = 1
    const val ChaosKinematicTargetRemoveScale = 3

    // Actor components serialize their UCS modified properties after the tagged properties.
    const val ActorComponentUCSModifiedPropertiesSparseStorage = 4

    const val RemoveUselessLandscapeMeshesCookedCollisionData = 6
    const val NaniteMaterialOverrideUsesEditorOnly = 11
    const val PCGPointStructuredSerializer = 13
    const val DynamicMeshAttributesSerializeBones = 15

    // -----<new versions can be added above this line>-------------------------------------------------
    const val VersionPlusOne = 18
    const val LatestVersion = VersionPlusOne - 1

    @JvmField val GUID = FGuid(0xE7086368u, 0x6B234C58u, 0x84391B70u, 0x16265E91u)

    @JvmStatic
    fun get(Ar: FArchive): Int {
        val ver = Ar.customVer(GUID)
        if (ver >= 0) {
            return ver
        }
        val game = Ar.game
        return when {
            game < GAME_UE4(25) -> BeforeCustomVersionWasAdded
            game < GAME_UE5(0) -> DisableLevelset_v14_10
            game < GAME_UE5(1) -> ChaosKinematicTargetRemoveScale
            game < GAME_UE5(2) -> ActorComponentUCSModifiedPropertiesSparseStorage
            game < GAME_UE5(3) -> RemoveUselessLandscapeMeshesCookedCollisionData
            game < GAME_UE5(4) -> NaniteMaterialOverrideUsesEditorOnly
            game < GAME_UE5(5) -> PCGPointStructuredSerializer
            game < GAME_UE5(6) -> DynamicMeshAttributesSerializeBones
            else -> LatestVersion
        }
    }
}
