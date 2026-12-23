package eu.wohlben.qits.cli.bootstrap.host;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The way in on a machine that reaches only public addresses (qits-4814). The release gate runs the
 * build itself (.config/qits/release-steps.yml); this catches the cheap mistakes before it.
 */
class ColdBuildTest {

    private static List<String> all(String regex, String text) {
        return Pattern.compile(regex, Pattern.MULTILINE).matcher(text).results()
                .map(match -> match.group(1)).toList();
    }

    @Test
    void everyPlatformJarTheProgramNeedsIsBuiltFromItsRepository() throws Exception {
        var pom = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(Path.of("pom.xml").toFile());
        var needed = (org.w3c.dom.NodeList) XPathFactory.newInstance().newXPath().evaluate(
                "/project/dependencies/dependency[groupId='eu.wohlben.qits'][not(scope='test')]"
                        + "/version", pom, XPathConstants.NODESET);
        List<String> properties = new ArrayList<>();
        for (int i = 0; i < needed.getLength(); i++) {
            properties.addAll(all("^\\$\\{(.+)}$", ((Element) needed.item(i)).getTextContent()));
        }

        // A jar missing from the script fails the build on a bare machine; one too many is a clone
        // for nothing.
        assertThat(properties).hasSize(needed.getLength()).isNotEmpty();
        assertThat(all("^install_release \\S+ (\\S+)",
                Files.readString(Path.of("docker/cold-build.sh"))))
                .containsExactlyInAnyOrderElementsOf(properties);
    }

    @Test
    void everyScriptTheReadmeTellsAPersonToRunExists() throws IOException {
        List<String> scripts = all("^ {4}(?:\\./)?(?:qits-bootstrap-cli/)?([\\w./-]+\\.sh)\\b",
                Files.readString(Path.of("README.md")));

        assertThat(scripts).contains("bootstrap.sh")
                .allSatisfy(script -> assertThat(Path.of(script)).isExecutable());
    }
}
