package dev.schniti.lodseedgen.ui;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;

/**
 * Optional ModMenu integration exposing the unified 5-slider LOD Config Screen
 * directly inside Mods -> Nvidium-Style LOD SeedGen -> Config.
 */
public final class ModMenuIntegration implements ModMenuApi {
    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        return LodConfigScreen::new;
    }
}
