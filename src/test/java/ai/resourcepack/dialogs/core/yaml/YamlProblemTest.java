package ai.resourcepack.dialogs.core.yaml;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A file the YAML reader refuses is reported with its problem and the line it is on, as the listing promises. */
class YamlProblemTest {

    private static String problemOf(String yaml) {
        InvalidConfigurationException e = assertThrows(InvalidConfigurationException.class, () -> new YamlConfiguration().loadFromString(yaml));
        return Loader.yamlProblem(e.getMessage());
    }

    @Test
    void aMissingColonSaysWhichLine() {
        String problem = problemOf("menu:\n  title: Hi\n  buttons\n  - label: Go\n");
        assertTrue(problem.matches(".*\\(line \\d+, column \\d+\\)$"), problem);
        assertFalse(problem.contains("Exception"), problem);
        assertFalse(problem.contains("\n"), problem);
    }

    @Test
    void aTabSaysWhichLine() {
        String problem = problemOf("menu:\n\ttitle: Hi\n");
        assertTrue(problem.contains("line 2"), problem);
    }

    @Test
    void aMessageWithNoPlaceIsKeptWhole() {
        assertEquals("unreadable", Loader.yamlProblem(null));
        assertEquals("something broke", Loader.yamlProblem("something broke"));
    }
}
