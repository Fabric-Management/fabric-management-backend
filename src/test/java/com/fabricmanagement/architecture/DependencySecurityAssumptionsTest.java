package com.fabricmanagement.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.util.ClassUtils;

/**
 * Guards the repository-owned assumptions behind the temporary dependency suppressions.
 *
 * <p>The classpath and source checks describe what this codebase depends on. The YAML checks
 * describe what its committed profiles request; external configuration can still override those
 * values at runtime. These guards therefore force a new review when the repository changes, but do
 * not claim that deployment-time configuration can never enable an affected feature.
 */
class DependencySecurityAssumptionsTest {

  private static final String APPLICATION_PACKAGE = "com.fabricmanagement..";
  private static final Path APPLICATION_RESOURCES = Path.of("src", "main", "resources");
  private static final JavaClasses APPLICATION_CLASSES =
      new ClassFileImporter()
          .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
          .importPackages("com.fabricmanagement");
  private static final String REVIEWED_SWAGGER_UI_BUNDLE =
      "META-INF/resources/webjars/swagger-ui/5.36.0/swagger-ui-bundle.js";

  @Test
  void webFluxMustRemainOffTheClasspath() {
    assertThat(
            ClassUtils.isPresent(
                "org.springframework.web.reactive.function.server.RouterFunction",
                getClass().getClassLoader()))
        .as(
            "CVE-2026-47885/CVE-2026-47889/CVE-2026-47891/CVE-2026-47892/"
                + "CVE-2026-47893: Spring WebFlux must remain absent while these version-pinned"
                + " suppressions are active")
        .isFalse();
  }

  @Test
  void xsltViewsMustRemainUnused() {
    assertNoProductionDependency(
        "org.springframework.web.servlet.view.xslt.XsltView",
        "CVE-2026-47884: XsltView usage requires a new path-resolution vulnerability"
            + " assessment");
    assertNoProductionDependency(
        "org.springframework.web.servlet.view.xslt.XsltViewResolver",
        "CVE-2026-47884: XsltViewResolver usage requires a new path-resolution vulnerability"
            + " assessment");
  }

  @Test
  void applicationControlledSpelMustRemainTheOnlySpelUsage() {
    assertNoProductionDependency(
        "org.springframework.expression.ExpressionParser",
        "CVE-2026-47886: ExpressionParser usage requires a new untrusted-SpEL vulnerability"
            + " assessment");
    assertNoProductionDependency(
        "org.springframework.expression.spel.standard.SpelExpressionParser",
        "CVE-2026-47886: SpelExpressionParser usage requires a new untrusted-SpEL vulnerability"
            + " assessment");
  }

  @Test
  void rSocketMustRemainUnused() {
    assertThat(ClassUtils.isPresent("io.rsocket.RSocket", getClass().getClassLoader()))
        .as(
            "CVE-2026-47888/CVE-2026-59331: RSocket must remain off the classpath while the"
                + " Spring Framework 6.2.19 and Spring Security 6.5.11 suppressions are active")
        .isFalse();
    assertNoProductionDependency(
        "org.springframework.messaging.rsocket.annotation.support.RSocketMessageHandler",
        "CVE-2026-47888: RSocketMessageHandler usage requires a new memory-leak vulnerability"
            + " assessment");
  }

  @Test
  void sseViewFragmentsMustRemainUnused() {
    assertNoProductionDependency(
        "org.springframework.web.servlet.ModelAndView",
        "CVE-2026-47890: ModelAndView usage requires a new SSE vulnerability assessment");
    assertNoProductionDependency(
        "org.springframework.web.servlet.view.FragmentsRendering",
        "CVE-2026-47890: Spring MVC view fragments require a new SSE vulnerability"
            + " assessment");
  }

  @Test
  void mvcFunctionalEndpointsMustRemainUnused() {
    ArchRule rule =
        noClasses()
            .that()
            .resideInAPackage(APPLICATION_PACKAGE)
            .should()
            .dependOnClassesThat()
            .resideInAPackage("org.springframework.web.servlet.function..")
            .as(
                "CVE-2026-59313: Spring MVC functional endpoints are forbidden while the"
                    + " spring-core 6.2.19 suppression is active");

    rule.check(APPLICATION_CLASSES);
  }

  @Test
  void simpleEvaluationContextAndSpelCompilerMustRemainUnused() throws IOException {
    assertNoProductionDependency(
        "org.springframework.expression.spel.support.SimpleEvaluationContext",
        "CVE-2026-59283: SimpleEvaluationContext requires a new vulnerability assessment");
    assertNoProductionDependency(
        "org.springframework.expression.spel.SpelParserConfiguration",
        "CVE-2026-59283: SpelParserConfiguration requires a new vulnerability assessment");

    List<YamlProperty> properties = loadApplicationYamlProperties();
    assertThat(properties)
        .as("CVE-2026-59283: application YAML profiles must be discoverable")
        .isNotEmpty();
    assertThat(properties)
        .as(
            "CVE-2026-59283: spring.expression.compiler.mode must remain absent from committed"
                + " application profiles")
        .noneMatch(
            property -> isPropertyOrDescendant(property.name(), "spring.expression.compiler.mode"));
  }

  @Test
  void selfPopulatingListsMustRemainUnused() {
    assertNoProductionDependency(
        "org.springframework.util.AutoPopulatingList",
        "CVE-2026-59282: AutoPopulatingList requires a new data-binding vulnerability"
            + " assessment");
    assertNoProductionDependency(
        "org.apache.commons.collections4.list.LazyList",
        "CVE-2026-59282: Commons Collections LazyList requires a new data-binding"
            + " vulnerability assessment");
    assertNoProductionDependency(
        "org.apache.commons.collections.list.LazyList",
        "CVE-2026-59282: legacy Commons Collections LazyList requires a new data-binding"
            + " vulnerability assessment");

    ArchRule customListRule =
        noClasses()
            .that()
            .resideInAPackage(APPLICATION_PACKAGE)
            .should()
            .beAssignableTo(List.class)
            .as(
                "CVE-2026-59282: production-defined List implementations require a new"
                    + " data-binding vulnerability assessment");

    customListRule.check(APPLICATION_CLASSES);
  }

  @Test
  void embeddedUnboundIdLdapMustRemainUnused() throws IOException {
    assertThat(
            ClassUtils.isPresent(
                "com.unboundid.ldap.listener.InMemoryDirectoryServer", getClass().getClassLoader()))
        .as(
            "CVE-2026-59270: embedded UnboundID LDAP must remain absent while the"
                + " spring-security-core 6.5.11 suppression is active")
        .isFalse();

    List<YamlProperty> properties = loadApplicationYamlProperties();
    assertThat(properties)
        .as("CVE-2026-59270: application YAML profiles must be discoverable")
        .isNotEmpty();
    assertThat(properties)
        .as(
            "CVE-2026-59270: spring.ldap.embedded configuration must remain absent from"
                + " committed application profiles")
        .noneMatch(property -> isPropertyOrDescendant(property.name(), "spring.ldap.embedded"));
  }

  @Test
  void webAuthnWithDistributedSessionsMustRemainUnused() {
    assertNoProductionDependency(
        "org.springframework.security.config.annotation.web.configurers.WebAuthnConfigurer",
        "CVE-2026-47841: enabling the WebAuthn DSL requires a new user-verification"
            + " vulnerability assessment");
    assertNoProductionDependency(
        "org.springframework.security.web.webauthn.api.UserVerificationRequirement",
        "CVE-2026-47841: using the WebAuthn API requires a new user-verification"
            + " vulnerability assessment");

    assertThat(ClassUtils.isPresent("com.webauthn4j.WebAuthnManager", getClass().getClassLoader()))
        .as(
            "CVE-2026-47841: webauthn4j must remain absent while the Spring Security 6.5.11"
                + " suppression is active")
        .isFalse();
    assertThat(
            ClassUtils.isPresent(
                "org.springframework.session.SessionRepository", getClass().getClassLoader()))
        .as(
            "CVE-2026-47841: distributed Spring Session must remain absent while the"
                + " Spring Security 6.5.11 suppression is active")
        .isFalse();
  }

  @Test
  void dPoPProofDecodingMustRemainOffTheClasspath() {
    assertThat(
            ClassUtils.isPresent(
                "org.springframework.security.oauth2.jwt.DPoPProofJwtDecoderFactory",
                getClass().getClassLoader()))
        .as(
            "CVE-2026-41707: the DPoP proof decoder must remain absent while the Spring Security"
                + " 6.5.11 suppression is active")
        .isFalse();
    assertThat(
            ClassUtils.isPresent(
                "org.springframework.security.oauth2.jwt.JwtDecoder", getClass().getClassLoader()))
        .as(
            "CVE-2026-41707: adding the OAuth2 JOSE module requires a new DPoP replay"
                + " vulnerability assessment")
        .isFalse();
  }

  @Test
  void actuatorEnvironmentEndpointMustRemainUnexposed() throws IOException {
    List<YamlProperty> exposureProperties =
        loadApplicationYamlProperties().stream()
            .filter(
                property ->
                    isPropertyOrIndexedValue(
                        property.name(), "management.endpoints.web.exposure.include"))
            .toList();

    assertThat(exposureProperties)
        .as(
            "CVE-2026-59284: at least one committed profile must declare the actuator exposure"
                + " allow-list")
        .isNotEmpty();

    List<String> exposedEndpoints =
        exposureProperties.stream()
            .flatMap(property -> commaSeparatedValues(property.value()))
            .toList();
    assertThat(exposedEndpoints)
        .as(
            "CVE-2026-59284: committed actuator exposure must contain neither env nor wildcard"
                + " while the Spring Cloud 4.3.3 suppression is active")
        .noneMatch(endpoint -> endpoint.equalsIgnoreCase("env") || endpoint.equals("*"));
  }

  @Test
  void elRequestMatcherMustRemainUnused() {
    assertNoProductionDependency(
        "org.springframework.security.web.util.matcher.ELRequestMatcher",
        "CVE-2026-59273: ELRequestMatcher usage requires a new untrusted-SpEL vulnerability"
            + " assessment");
  }

  @Test
  void swaggerUiMustRemainDisabledByDefaultAndInProduction() throws IOException {
    List<YamlProperty> switches =
        loadApplicationYamlProperties().stream()
            .filter(property -> property.name().equals("springdoc.swagger-ui.enabled"))
            .toList();

    assertThat(valuesIn(switches, "application.yml"))
        .as(
            "CVE-2026-144292/CVE-2026-140391: Swagger UI must stay off in the base profile while"
                + " the DOMPurify 3.4.17 suppression is active")
        .containsOnly("false");
    assertThat(valuesIn(switches, "application-prod.yml"))
        .as(
            "CVE-2026-144292/CVE-2026-140391: Swagger UI must stay off in the prod profile while"
                + " the DOMPurify 3.4.17 suppression is active")
        .containsOnly("false");
  }

  @Test
  void swaggerUiWebjarMustRemainTheReviewedVersion() {
    assertThat(getClass().getClassLoader().getResource(REVIEWED_SWAGGER_UI_BUNDLE))
        .as(
            "CVE-2026-144292/CVE-2026-140391: a new swagger-ui webjar needs a new DOMPurify"
                + " call-site review and a new suppression decision")
        .isNotNull();
  }

  private static void assertNoProductionDependency(String className, String reason) {
    ArchRule rule =
        noClasses()
            .that()
            .resideInAPackage(APPLICATION_PACKAGE)
            .should()
            .dependOnClassesThat()
            .haveFullyQualifiedName(className)
            .as(reason);

    rule.check(APPLICATION_CLASSES);
  }

  private static List<YamlProperty> loadApplicationYamlProperties() throws IOException {
    List<Path> yamlFiles;
    try (Stream<Path> files = Files.list(APPLICATION_RESOURCES)) {
      yamlFiles =
          files
              .filter(Files::isRegularFile)
              .filter(
                  path ->
                      path.getFileName().toString().startsWith("application")
                          && path.getFileName().toString().endsWith(".yml"))
              .sorted()
              .toList();
    }

    assertThat(yamlFiles)
        .as("Spring suppression guards: application*.yml profiles must be discovered dynamically")
        .isNotEmpty();

    return yamlFiles.stream().flatMap(DependencySecurityAssumptionsTest::loadYaml).toList();
  }

  private static Stream<YamlProperty> loadYaml(Path yamlFile) {
    try {
      return new YamlPropertySourceLoader()
          .load(yamlFile.getFileName().toString(), new FileSystemResource(yamlFile)).stream()
              .filter(EnumerablePropertySource.class::isInstance)
              .map(propertySource -> (EnumerablePropertySource<?>) propertySource)
              .flatMap(
                  propertySource ->
                      Arrays.stream(propertySource.getPropertyNames())
                          .map(
                              name ->
                                  new YamlProperty(
                                      yamlFile, name, propertySource.getProperty(name))));
    } catch (IOException exception) {
      throw new UncheckedIOException("Cannot read application profile " + yamlFile, exception);
    }
  }

  private static boolean isPropertyOrDescendant(String candidate, String propertyName) {
    return candidate.equals(propertyName)
        || candidate.startsWith(propertyName + ".")
        || candidate.startsWith(propertyName + "[");
  }

  private static boolean isPropertyOrIndexedValue(String candidate, String propertyName) {
    return candidate.equals(propertyName) || candidate.startsWith(propertyName + "[");
  }

  private static Stream<String> commaSeparatedValues(Object value) {
    return Arrays.stream(String.valueOf(value).split(","))
        .map(String::trim)
        .filter(token -> !token.isEmpty());
  }

  private static List<String> valuesIn(List<YamlProperty> properties, String fileName) {
    return properties.stream()
        .filter(property -> property.file().getFileName().toString().equals(fileName))
        .map(property -> String.valueOf(property.value()))
        .toList();
  }

  private record YamlProperty(Path file, String name, Object value) {}
}
