package com.ledgerly;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Enforces architectural package boundaries across ledger, risk, and ai layers (PRD R1, Rule 1).
 */
class ArchitectureBoundaryTest {

    private static final Path MAIN_ROOT = Path.of("src", "main", "java", "com", "ledgerly");
    private static final Pattern IMPORT_PATTERN = Pattern.compile(
        "^\\s*import\\s+(?:static\\s+)?([A-Za-z0-9_.*]+)\\s*;",
        Pattern.MULTILINE
    );

    @Test
    void ledgerAuditSecurityRiskAndActionsNeverImportSpringAiOrAiPackage() throws IOException {
        for (String pkg : List.of("ledger", "audit", "security", "risk", "actions")) {
            for (Path file : javaFiles(pkg)) {
                List<String> imports = extractImports(file);
                assertThat(imports)
                    .as("Package %s must not import Spring AI or ai (%s)", pkg, file)
                    .noneMatch(imp -> imp.startsWith("org.springframework.ai")
                        || imp.startsWith("com.openai")
                        || imp.startsWith("com.ledgerly.ai"));
            }
        }
    }

    @Test
    void ledgerNeverImportsRiskOrActionsPackageAndProposalsLiveInActions() throws IOException {
        for (Path file : javaFiles("ledger")) {
            assertThat(file.getFileName().toString())
                .as("Proposal classes must live in actions, not ledger")
                .doesNotStartWith("ActionProposal");
            List<String> imports = extractImports(file);
            assertThat(imports)
                .as("Package ledger must stay independent of risk and actions (%s)", file)
                .noneMatch(imp -> imp.startsWith("com.ledgerly.risk")
                    || imp.startsWith("com.ledgerly.actions"));
        }
        assertThat(javaFiles("actions")).isNotEmpty();
    }

    @Test
    void actionsNeverImportsRiskPackage() throws IOException {
        for (Path file : javaFiles("actions")) {
            List<String> imports = extractImports(file);
            assertThat(imports)
                .as("Package actions must stay independent of risk (%s)", file)
                .noneMatch(imp -> imp.startsWith("com.ledgerly.risk"));
        }
    }

    @Test
    void aiReadsRiskAndActionsOnlyThroughServicesWithoutDirectJdbcAccess() throws IOException {
        for (Path file : javaFiles("ai")) {
            List<String> imports = extractImports(file);
            assertThat(imports)
                .as("Package ai must access risk only through services, not direct JDBC/DataSource/JPA (%s)", file)
                .noneMatch(imp -> imp.startsWith("org.springframework.jdbc")
                    || imp.startsWith("javax.sql.DataSource")
                    || imp.startsWith("jakarta.persistence"));
        }
    }

    private static List<String> extractImports(Path file) throws IOException {
        String source = Files.readString(file);
        Matcher matcher = IMPORT_PATTERN.matcher(source);
        List<String> imports = new ArrayList<>();
        while (matcher.find()) {
            imports.add(matcher.group(1));
        }
        return imports;
    }

    private static List<Path> javaFiles(String subpackage) throws IOException {
        Path dir = MAIN_ROOT.resolve(subpackage);
        if (!Files.exists(dir)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(p -> p.toString().endsWith(".java")).toList();
        }
    }
}
