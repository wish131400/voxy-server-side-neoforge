package dev.xantha.vss.client;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.xantha.vss.client.VSSServerConfigScreen.ConfigNumberField;
import dev.xantha.vss.config.VSSServerConfig;
import java.util.List;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.Test;

class VSSServerConfigScreenTest {
    @Test void invalidLastFieldLeavesEarlierSettingsUntouchedUntilCorrected() {
        dev.xantha.vss.testutil.MinecraftTestBootstrap.initialize();
        var config = new VSSServerConfig();
        var first = mock(EditBox.class);
        var last = mock(EditBox.class);
        when(first.getValue()).thenReturn("47");
        when(last.getValue()).thenReturn("15", "96");
        var owner = new ConfigNumberField(Component.empty(), first, 16, 2048,
                value -> config.singleplayerGenerationRadiusChunks = value, 0, 0);
        var guests = new ConfigNumberField(Component.empty(), last, 16, 2048,
                value -> config.multiplayerGenerationRadiusChunks = value, 0, 0);
        var fields = List.of(owner, guests);
        assertSame(guests, ConfigNumberField.applyAll(fields));
        assertEquals(16, config.singleplayerGenerationRadiusChunks);
        assertEquals(16, config.multiplayerGenerationRadiusChunks);
        assertNull(ConfigNumberField.applyAll(fields));
        assertEquals(47, config.singleplayerGenerationRadiusChunks);
        assertEquals(96, config.multiplayerGenerationRadiusChunks);
    }
}
