package com.feipi.session.browser.index.store.sqlite.loader;

import static org.assertj.core.api.Assertions.assertThat;

import com.feipi.session.browser.domain.normalized.ToolOutcomeCounts;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ToolOutcomeMetadataTest {
  @TempDir Path directory;

  @Test
  void separatesMeasuredZeroFromMissingOrMismatchedMetadata() throws IOException {
    Path artifact = Files.writeString(directory.resolve("synthetic.json"), "{}");
    Path meta = directory.resolve("synthetic.meta.json");
    assertThat(ToolOutcomeMetadata.read(directory, artifact, 2)).isEmpty();

    Files.writeString(
        meta,
        """
        {"contentSize":2,"toolOutcomes":{}}
        """);
    assertThat(ToolOutcomeMetadata.read(directory, artifact, 2)).contains(java.util.Map.of());

    Files.writeString(
        meta,
        """
        {"contentSize":2,"toolOutcomes":{"synthetic-tool":{"calls":4,"failed":1}}}
        """);
    assertThat(ToolOutcomeMetadata.read(directory, artifact, 2))
        .contains(java.util.Map.of("synthetic-tool", new ToolOutcomeCounts(4, 1)));
    assertThat(ToolOutcomeMetadata.read(directory, artifact, 3)).isEmpty();
  }

  @Test
  void doesNotUseArtifactsOutsideThePublishedRootOrLinkedSidecars() throws IOException {
    Path root = Files.createDirectories(directory.resolve("published"));
    Path artifact = Files.writeString(directory.resolve("synthetic.json"), "{}");
    Path meta =
        Files.writeString(
            directory.resolve("synthetic.meta.json"),
            """
        {"contentSize":2,"toolOutcomes":{}}
        """);
    assertThat(ToolOutcomeMetadata.read(root, artifact, 2)).isEmpty();
    Path local = Files.writeString(root.resolve("synthetic.json"), "{}");
    Files.createSymbolicLink(root.resolve("synthetic.meta.json"), meta);
    assertThat(ToolOutcomeMetadata.read(root, local, 2)).isEmpty();
  }
}
