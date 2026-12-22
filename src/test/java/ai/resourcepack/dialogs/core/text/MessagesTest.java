package ai.resourcepack.dialogs.core.text;

import ai.resourcepack.common.text.MessagesAudit;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MessagesTest {

    @Test
    void theCodeAndMessagesYmlAgree() throws Exception {
        assertEquals(List.of(), MessagesAudit.of(Path.of("src/main/java"))
                .within("console")
                .built("help.", "commands.redrew", "commands.not-redrawn")
                .filledElsewhere("console.item-pictures", "console.item-pictures-some", "console.item-pictures-none",
                        "console.item-pictures-no-packs", "players.validation-format")
                .problems());
    }
}
