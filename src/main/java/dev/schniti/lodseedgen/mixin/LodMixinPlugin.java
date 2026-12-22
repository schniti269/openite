package dev.schniti.lodseedgen.mixin;

import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Mixin plugin that conditionally enables Iris DH-bridge mixins only when Iris is present
 * and Distant Horizons itself is not loaded.
 */
public final class LodMixinPlugin implements IMixinConfigPlugin {
    private boolean irisBridgeAllowed;

    @Override
    public void onLoad(String mixinPackage) {
        var loader = FabricLoader.getInstance();
        irisBridgeAllowed = loader.isModLoaded("iris") && !loader.isModLoaded("distanthorizons");
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (mixinClassName.contains(".Iris")) {
            return irisBridgeAllowed;
        }
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }
}
