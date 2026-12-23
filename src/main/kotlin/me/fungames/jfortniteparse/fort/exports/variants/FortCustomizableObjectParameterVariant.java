package me.fungames.jfortniteparse.fort.exports.variants;

import me.fungames.jfortniteparse.fort.objects.variants.BaseVariantDef;
import org.jetbrains.annotations.Nullable;

import java.util.List;

public class FortCustomizableObjectParameterVariant extends FortCosmeticVariantBackedByArray {
    public List<BaseVariantDef> ParameterOptions;

    @Nullable
    @Override
    public List<? extends BaseVariantDef> getVariants() {
        return ParameterOptions;
    }
}
