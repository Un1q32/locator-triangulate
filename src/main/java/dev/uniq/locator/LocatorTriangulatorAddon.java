package dev.uniq.locator;

import com.mojang.logging.LogUtils;
import dev.uniq.locator.modules.LocatorTriangulator;
import meteordevelopment.meteorclient.addons.MeteorAddon;
import meteordevelopment.meteorclient.systems.modules.Modules;
import org.slf4j.Logger;

public class LocatorTriangulatorAddon extends MeteorAddon {
    public static final Logger LOG = LogUtils.getLogger();

    @Override
    public void onInitialize() {
        LOG.info("Initializing Locator Triangulator");
        Modules.get().add(new LocatorTriangulator());
    }

    @Override
    public String getPackage() {
        return "dev.uniq.locator";
    }
}
