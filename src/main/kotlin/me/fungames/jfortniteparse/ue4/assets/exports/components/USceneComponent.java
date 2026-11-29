package me.fungames.jfortniteparse.ue4.assets.exports.components;

import kotlin.Lazy;
import me.fungames.jfortniteparse.ue4.assets.enums.EDetailMode;
import me.fungames.jfortniteparse.ue4.assets.reader.FAssetArchive;
import me.fungames.jfortniteparse.ue4.objects.core.math.FBoxSphereBounds;
import me.fungames.jfortniteparse.ue4.objects.core.math.FRotator;
import me.fungames.jfortniteparse.ue4.objects.core.math.FVector;
import me.fungames.jfortniteparse.ue4.objects.uobject.FMulticastScriptDelegate;
import me.fungames.jfortniteparse.ue4.objects.uobject.FName;
import me.fungames.jfortniteparse.ue4.objects.uobject.FPackageIndex;
import me.fungames.jfortniteparse.ue4.versions.FUE5SpecialProjectStreamObjectVersion;
import org.jetbrains.annotations.NotNull;

import java.util.List;

public class USceneComponent extends UActorComponent {
    public FPackageIndex /*WeakObjectProperty PhysicsVolume*/ PhysicsVolume;
    public Lazy<USceneComponent> AttachParent;
    public FName AttachSocketName;
    public List<Lazy<USceneComponent>> AttachChildren;
    public List<Lazy<USceneComponent>> ClientAttachedChildren;
    public FVector RelativeLocation;
    public FRotator RelativeRotation;
    public FVector RelativeScale3D;
    public FVector ComponentVelocity;
    public Boolean bComponentToWorldUpdated;
    public Boolean bAbsoluteLocation;
    public Boolean bAbsoluteRotation;
    public Boolean bAbsoluteScale;
    public Boolean bVisible;
    public Boolean bShouldBeAttached;
    public Boolean bShouldSnapLocationWhenAttached;
    public Boolean bShouldSnapRotationWhenAttached;
    public Boolean bShouldUpdatePhysicsVolume;
    public Boolean bHiddenInGame;
    public Boolean bBoundsChangeTriggersStreamingDataRebuild;
    public Boolean bUseAttachParentBound;
    public EComponentMobility Mobility;
    public EDetailMode DetailMode;
    public FMulticastScriptDelegate PhysicsVolumeChangedDelegate;
    public FBoxSphereBounds Bounds;

    @Override
    public void deserialize(@NotNull FAssetArchive Ar, int validPos) {
        super.deserialize(Ar, validPos);
        boolean computeBounds = Boolean.TRUE.equals(getOrNull("bComputeBoundsOnceForGame", Boolean.class))
            || Boolean.TRUE.equals(getOrNull("bComputedBoundsOnceForGame", Boolean.class));
        if (computeBounds && FUE5SpecialProjectStreamObjectVersion.get(Ar) >= FUE5SpecialProjectStreamObjectVersion.SerializeSceneComponentStaticBounds) {
            boolean isCooked = Ar.readBoolean();
            if (isCooked) {
                Bounds = new FBoxSphereBounds(Ar);
            }
        }
    }

    public enum EComponentMobility {
        Static,
        Stationary,
        Movable
    }
}
