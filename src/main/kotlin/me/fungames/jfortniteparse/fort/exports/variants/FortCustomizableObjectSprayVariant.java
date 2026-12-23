package me.fungames.jfortniteparse.fort.exports.variants;

import me.fungames.jfortniteparse.fort.objects.PrimaryAssetId;
import me.fungames.jfortniteparse.ue4.assets.UStruct;

public class FortCustomizableObjectSprayVariant extends FortCosmeticVariant {
    public SprayCustomization DefaultSprayCustomization;

    @UStruct
    public static class SprayCustomization {
        public PrimaryAssetId TextureSource;
    }
}
