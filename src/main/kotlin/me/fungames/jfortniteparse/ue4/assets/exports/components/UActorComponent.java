package me.fungames.jfortniteparse.ue4.assets.exports.components;

import kotlin.Lazy;
import me.fungames.jfortniteparse.ue4.assets.UProperty;
import me.fungames.jfortniteparse.ue4.assets.UStruct;
import me.fungames.jfortniteparse.ue4.assets.exports.UObject;
import me.fungames.jfortniteparse.ue4.assets.reader.FAssetArchive;
import me.fungames.jfortniteparse.ue4.objects.core.misc.FGuid;
import me.fungames.jfortniteparse.ue4.objects.uobject.FMulticastScriptDelegate;
import me.fungames.jfortniteparse.ue4.objects.uobject.FName;
import me.fungames.jfortniteparse.ue4.objects.uobject.FPackageIndex;
import me.fungames.jfortniteparse.ue4.versions.FFortniteReleaseBranchCustomObjectVersion;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;

public class UActorComponent extends UObject {
    //public FActorComponentTickFunction PrimaryComponentTick;
    @UProperty(skipPrevious = 1)
    public List<FName> ComponentTags;
    public List<FPackageIndex /*AssetUserData*/> AssetUserData;
    public Integer UCSSerializationIndex;
    public Boolean bNetAddressable;
    public Boolean bReplicates;
    public Boolean bAutoActivate;
    public Boolean bIsActive;
    public Boolean bEditableWhenInherited;
    public Boolean bCanEverAffectNavigation;
    public Boolean bIsEditorOnly;
    public EComponentCreationMethod CreationMethod;
    public FMulticastScriptDelegate OnComponentActivated;
    public FMulticastScriptDelegate OnComponentDeactivated;
    public List<FSimpleMemberReference> UCSModifiedProperties;

    @Override
    public void deserialize(@NotNull FAssetArchive Ar, int validPos) {
        super.deserialize(Ar, validPos);
        // Most components end with their tagged properties, CUE4Parse has the same check.
        if (Ar.pos() == validPos) {
            return;
        }
        if (FFortniteReleaseBranchCustomObjectVersion.get(Ar) >= FFortniteReleaseBranchCustomObjectVersion.ActorComponentUCSModifiedPropertiesSparseStorage) {
            int num = Ar.readInt32();
            UCSModifiedProperties = new ArrayList<>();
            for (int i = 0; i < num; i++) {
                FSimpleMemberReference ref = new FSimpleMemberReference();
                ref.MemberParent = Ar.readObject();
                ref.MemberName = Ar.readFName();
                ref.MemberGuid = new FGuid(Ar);
                UCSModifiedProperties.add(ref);
            }
        }
    }

    public enum EComponentCreationMethod {
        Native,
        SimpleConstructionScript,
        UserConstructionScript,
        Instance
    }

    @UStruct
    public static class FSimpleMemberReference {
        public Lazy<UObject> MemberParent;
        public FName MemberName;
        public FGuid MemberGuid;
    }
}
