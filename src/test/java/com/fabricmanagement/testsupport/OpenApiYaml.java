package com.fabricmanagement.testsupport;

import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

/**
 * YAML parsers for the exported OpenAPI contract.
 *
 * <p>SnakeYAML refuses documents above 3 MiB by default, and Jackson's YAML mapper inherits that
 * ceiling. The exported contract passed it, so tests that read the contract use these parsers.
 */
public final class OpenApiYaml {

  /** Generous headroom over the current contract size; it only guards against runaway input. */
  public static final int CODE_POINT_LIMIT = 32 * 1024 * 1024;

  private OpenApiYaml() {}

  public static Yaml snakeYaml() {
    return new Yaml(loaderOptions());
  }

  public static YAMLMapper mapper() {
    return new YAMLMapper(YAMLFactory.builder().loaderOptions(loaderOptions()).build());
  }

  private static LoaderOptions loaderOptions() {
    LoaderOptions options = new LoaderOptions();
    options.setCodePointLimit(CODE_POINT_LIMIT);
    return options;
  }
}
