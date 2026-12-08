package com.fabricmanagement.architecture;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideOutsideOfPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;
import static org.assertj.core.api.Assertions.assertThat;

import com.fabricmanagement.production.core.workorder.app.ProcessSpecsContribution;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * ArchUnit tests enforcing the Backend Architecture Constitution v1.0.
 *
 * <p>Each test maps to a specific "Rule" (Kural) in the Constitution document. Tests are organized
 * by Constitution article (Madde) number.
 *
 * <h2>Strategy: "Freeze + Enforce"</h2>
 *
 * <ul>
 *   <li>Rules that the codebase currently PASSES → enabled, will catch regressions
 *   <li>Rules that have KNOWN violations → documented with violation count, act as tracker
 * </ul>
 *
 * @see <a href="agent/skills/fabric management backend /BACKEND_ARCHITECTURE_CONSTITUTION.md">
 *     Constitution v1.0</a>
 */
class ConstitutionArchTest {

  private static JavaClasses allClasses;

  @BeforeAll
  static void importClasses() {
    allClasses =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.fabricmanagement");
  }

  @Test
  void organizationNamesHaveOneProductionWriter() {
    organizationNameWriterRule().check(allClasses);
  }

  @Test
  void organizationNameWriterRuleRejectsDirectCalls() {
    for (Class<?> probe : List.of(DirectSetNameProbe.class, DirectUpdateProbe.class)) {
      var classes = new ClassFileImporter().importClasses(probe);
      assertThat(organizationNameWriterRule().evaluate(classes).hasViolation()).isTrue();
    }
  }

  private static ArchRule organizationNameWriterRule() {
    var organization = com.fabricmanagement.platform.organization.domain.Organization.class;
    return noClasses()
        .that()
        .doNotHaveFullyQualifiedName(organization.getName())
        .and()
        .doNotHaveFullyQualifiedName(
            "com.fabricmanagement.platform.organization.app.OrganizationNamingService")
        .should()
        .callMethod(organization, "setName", String.class)
        .orShould()
        .callMethod(organization, "update", String.class, String.class)
        .because(
            "Java callers must synchronise company names through OrganizationNamingService. "
                + "This rule cannot detect SQL or JPQL writes");
  }

  static class DirectSetNameProbe {
    void rename(com.fabricmanagement.platform.organization.domain.Organization organization) {
      organization.setName("Willow Cloth Ltd");
    }
  }

  static class DirectUpdateProbe {
    void rename(com.fabricmanagement.platform.organization.domain.Organization organization) {
      organization.update("Willow Cloth Ltd", "GB123456789");
    }
  }

  @Test
  void membershipProvisioningMethodsHaveExplicitCallers() {
    String userApp = "com.fabricmanagement.platform.user.app.";
    String bootstrap = "com.fabricmanagement.common.infrastructure.bootstrap.";
    String authApp = "com.fabricmanagement.platform.auth.app.";
    String orgApp = "com.fabricmanagement.platform.organization.app.";
    String partnerApp = "com.fabricmanagement.platform.tradingpartner.app.";
    var contactProvisioners =
        Set.of(
            userApp + "UserCreationService",
            authApp + "AccountSetupService",
            authApp + "UserInvitationEventListener",
            authApp + "onboarding.ProvisionExistingIdentityStep",
            partnerApp + "PartnerUserInvitationEventListener");
    var callers =
        Map.of(
            userApp + "UserDepartmentService.assignDepartmentForProvisioning",
            Set.of(userApp + "UserCreationService"),
            userApp + "UserWorkLocationService.assignLocationForProvisioning",
            Set.of(userApp + "UserCreationService"),
            userApp + "UserCreationService.createInternalUserForProvisioning",
            Set.of(
                bootstrap + "PlatformOperatorDevSeeder",
                bootstrap + "SalesQuoteDemoSeeder",
                bootstrap + "UserSeeder"),
            userApp + "UserCreationService.createExternalUserForProvisioning",
            Set.of(
                userApp + "UserCreationService",
                bootstrap + "PartnerUserSeeder",
                partnerApp + "PartnerUserService"),
            userApp + "UserContactAssignmentService.assignContactForProvisioning",
            contactProvisioners,
            userApp + "UserContactAssignmentService.makeProvisionedContactDefault",
            contactProvisioners,
            userApp + "UserContactAssignmentService.assignContactFromMemberCreation",
            Set.of(userApp + "UserCreationService"),
            userApp + "UserAddressAssignmentService.assignAddressForProvisioning",
            Set.of(
                userApp + "UserCreationService",
                userApp + "UserAddressAutoService",
                userApp + "UserProfileService"),
            orgApp + "OrganizationContactAssignmentService.ensureOnboardingContact",
            Set.of(
                bootstrap + "SalesDemoSeeder",
                orgApp + "CompanyOnboardingProfileService",
                authApp + "onboarding.AssignContactAndAddressStep"),
            orgApp + "OrganizationAddressAssignmentService.assignAddressForProvisioning",
            Set.of(
                bootstrap + "PartnerNetworkDemoSeeder",
                orgApp + "CompanyOnboardingProfileService",
                authApp + "onboarding.AssignContactAndAddressStep"));
    var violations = new TreeSet<String>();
    for (JavaClass source : allClasses) {
      for (var call : source.getMethodCallsFromSelf()) {
        String target = call.getTargetOwner().getName() + "." + call.getTarget().getName();
        if (callers.containsKey(target) && !callers.get(target).contains(source.getName())) {
          violations.add(call.getDescription());
        }
      }
    }
    assertThat(violations)
        .as("Only listed callers may provision membership without a route actor")
        .isEmpty();
  }

  @Test
  void frontendRouteLiteralsAreCentralizedInAppRoutes() throws Exception {
    List<Path> roots =
        List.of(
            Path.of("src/main/java/com/fabricmanagement/flowboard/decision/app"),
            Path.of("src/main/java/com/fabricmanagement/flowboard/task/app"),
            Path.of("src/main/java/com/fabricmanagement/sales/salesorder/app"));
    var violations = new TreeSet<String>();
    for (Path root : roots) {
      try (var files = Files.walk(root)) {
        files
            .filter(path -> path.toString().endsWith(".java"))
            .forEach(
                path -> {
                  try {
                    String source = Files.readString(path);
                    if (source.matches("(?s).*\"/(sales|decisions|flowboard)[^\"]*\".*")) {
                      violations.add(path.toString());
                    }
                  } catch (java.io.IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                  }
                });
      }
    }
    assertThat(violations)
        .as("Frontend route literals must be built by common.infrastructure.web.AppRoutes")
        .isEmpty();
  }

  @Test
  void salesOrderInternalEntriesHaveOnlyAllowListedDirectProductionCallers() {
    String service = "com.fabricmanagement.sales.salesorder.app.SalesOrderService";
    // Only the customer's approval confirms an order; demo data is seeded confirmed.
    Map<String, String> callers =
        Map.of(
            "confirmApprovedByCustomer",
                "com.fabricmanagement.sales.salesorder.app.CustomerApprovalDecisionService",
            "confirmDemoSeedOrder",
                "com.fabricmanagement.common.infrastructure.bootstrap.SalesDemoSeeder");

    classes()
        .should(
            new ArchCondition<JavaClass>(
                "respect the direct-call boundary of sales-order internal entries") {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                origin.getMethodCallsFromSelf().stream()
                    .filter(call -> call.getTargetOwner().getName().equals(service))
                    .filter(call -> callers.containsKey(call.getTarget().getName()))
                    .forEach(
                        call -> {
                          boolean allowed =
                              origin.getName().equals(callers.get(call.getTarget().getName()))
                                  && !java.util.Arrays.asList(origin.getPackageName().split("\\."))
                                      .contains("api");
                          events.add(
                              new SimpleConditionEvent(call, allowed, call.getDescription()));
                        });
              }
            })
        .check(allClasses);
  }

  /**
   * PAYMENT-PLAN-16 S1: the demo seed agrees a payment plan with an approval recorded as demo data.
   * Only the sales demo seeder may do that; no endpoint and no other class reaches it. The one
   * other caller is {@code DemoSeedPlanning}, which takes the approver's authority from it and is
   * itself reachable only by the seeder (see the next rule).
   */
  @Test
  void demoSeedPlanAgreementIsCalledOnlyByTheSalesDemoSeeder() {
    String agreement = "com.fabricmanagement.sales.salesorder.app.DemoSeedPlanAgreement";
    String planning = "com.fabricmanagement.sales.salesorder.app.DemoSeedPlanning";
    String seeder = "com.fabricmanagement.common.infrastructure.bootstrap.SalesDemoSeeder";
    var violations = new TreeSet<String>();
    for (JavaClass source : allClasses) {
      if (source.getName().equals(agreement) || source.getName().equals(seeder)) continue;
      boolean planningTakingAuthority = source.getName().equals(planning);
      for (var call : source.getMethodCallsFromSelf()) {
        if (call.getTargetOwner().getName().equals(agreement)
            && !(planningTakingAuthority && call.getTarget().getName().equals("authority"))) {
          violations.add(call.getDescription());
        }
      }
    }
    assertThat(violations)
        .as("Only SalesDemoSeeder may agree a payment plan as demo data")
        .isEmpty();
  }

  /**
   * PAYMENT-PLAN-16 S1: the demo seed leaves a draft order as planning left it finished, without
   * any planner acting. Only the sales demo seeder may do that; no endpoint and no other class
   * reaches it.
   */
  @Test
  void demoSeedPlanningIsCalledOnlyByTheSalesDemoSeeder() {
    String planning = "com.fabricmanagement.sales.salesorder.app.DemoSeedPlanning";
    String seeder = "com.fabricmanagement.common.infrastructure.bootstrap.SalesDemoSeeder";
    var violations = new TreeSet<String>();
    for (JavaClass source : allClasses) {
      if (source.getName().equals(planning) || source.getName().equals(seeder)) continue;
      for (var call : source.getMethodCallsFromSelf()) {
        if (call.getTargetOwner().getName().equals(planning)) {
          violations.add(call.getDescription());
        }
      }
    }
    assertThat(violations)
        .as("Only SalesDemoSeeder may take a draft order through planning as demo data")
        .isEmpty();
  }

  // ═══════════════════════════════════════════════════════════════════
  // Article 2: Layered Architecture
  // ═══════════════════════════════════════════════════════════════════

  @Nested
  @DisplayName("Article 2 — Layered Architecture")
  class LayerArchitectureTests {

    @Test
    @DisplayName("Rule 2.1: 'application' package is forbidden, use 'app'")
    void applicationPackageShouldNotExist() {
      // ✅ CLEAN: All known violations fixed (2026-03-23):
      //   - flowboard/automation/application/ → domain/port/out/
      //   - flowboard/generator/application/ → domain/port/out/
      //   - human/core/employee/application/ → app/
      //   - production/core/lineage/application/ → app/

      ArchRule rule =
          noClasses()
              .that()
              .resideInAPackage("com.fabricmanagement..")
              .should()
              .resideInAPackage("..application..")
              .as("Rule 2.1: 'application' package string is forbidden — use 'app' instead");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("Rule 2.2: domain layer must not depend on api or app layers")
    void domainShouldNotDependOnApiOrApp() {
      // Existing violation (1 count):
      //   - human/compliance/domain/EmployeeCompliancePolicy →
      // compliance/app/EmployeeComplianceContext

      ArchRule rule =
          noClasses()
              .that()
              .resideInAPackage("..domain..")
              .and()
              .resideOutsideOfPackage("com.fabricmanagement.human.compliance.domain..")
              .should()
              .dependOnClassesThat()
              .resideInAnyPackage("..api..", "..app..", "..application..")
              .as(
                  "Rule 2.2: domain layer must not depend on external layers"
                      + " (imports to api, app, application are forbidden)."
                      + " (1 existing violation frozen: human/compliance/domain)");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("Rule 2.2: infra layer must not depend on api or app layers")
    void infraShouldNotDependOnApiOrApp() {
      // Documented design exception (1 class):
      //   - WebSocketAuthInterceptor: Spring ChannelInterceptor (security infra) legitimately
      //     needs JwtService for WebSocket auth. Moving to app layer would misrepresent its role.
      //
      // EmailNotificationSender was moved from infra/email/ to app/adapter/email/ — resolved.

      ArchRule rule =
          noClasses()
              .that()
              .resideInAPackage("..infra..")
              .and()
              .resideOutsideOfPackage("com.fabricmanagement.notification.hub.infra.websocket..")
              .should()
              .dependOnClassesThat()
              .resideInAnyPackage("..api..", "..app..", "..application..")
              .as(
                  "Rule 2.2: infra layer can only depend on domain layer."
                      + " (1 documented exception: WebSocketAuthInterceptor — security infra)");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("Rule 2.3: DTOs must reside in the module root dto/ package, not under api/")
    void dtosShouldNotResideUnderApi() {
      // ✅ CLEAN: All known violations fixed (2026-03-23):
      //   - costing/api/dto/ → dto/
      //   - flowboard/dashboard/api/dto/ (and subpackages) → dto/
      //   - human/payroll/api/dto/ → dto/
      //   - sales/quote/api/dto/ → dto/
      //   - sales/sample/api/dto/ → dto/

      ArchRule rule =
          noClasses()
              .that()
              .resideInAPackage("com.fabricmanagement..")
              .should()
              .resideInAPackage("..api.dto..")
              .as(
                  "Rule 2.3: DTOs must be in the module's root dto/ package, api/dto/ is"
                      + " forbidden.");

      rule.check(allClasses);
    }
  }

  // ═══════════════════════════════════════════════════════════════════
  // Article 3: Cross-Module Communication
  // ═══════════════════════════════════════════════════════════════════

  @Nested
  @DisplayName("Article 3 — Cross-Module Communication")
  class CrossModuleCommunicationTests {

    @Test
    @DisplayName("Rule 3.2: Event classes must reside only under domain/event/")
    void eventsShouldResideInDomainEventPackage() {
      // ✅ CLEAN: All known violations fixed (2026-03-23):
      //   - flowboard/task/app/event/ → domain/event/
      //   - inventory/rules/app/event/ → domain/event/

      ArchRule rule =
          noClasses()
              .that()
              .areAssignableTo(com.fabricmanagement.common.infrastructure.events.DomainEvent.class)
              .should()
              .resideInAPackage("..app.event..")
              .as(
                  "Rule 3.2: DomainEvent subclasses must reside under domain/event/,"
                      + " app/event/ is forbidden");

      rule.check(allClasses);
    }

    @Test
    @DisplayName(
        "Rule 3.3: finance.payment must not depend on finance.invoice.domain.Invoice entity")
    void financePaymentShouldNotDependOnInvoiceEntity() {
      ArchRule rule =
          noClasses()
              .that()
              .resideInAPackage("com.fabricmanagement.finance.payment..")
              .should()
              .dependOnClassesThat()
              .haveFullyQualifiedName("com.fabricmanagement.finance.invoice.domain.Invoice")
              .as(
                  "Rule 3.3: finance.payment must use InvoicePaymentPort — direct Invoice entity"
                      + " import is forbidden");

      rule.check(allClasses);
    }
  }

  // ═══════════════════════════════════════════════════════════════════
  // Article 4: Domain Model Rules
  // ═══════════════════════════════════════════════════════════════════

  @Nested
  @DisplayName("Article 4 — Domain Model")
  class DomainModelTests {

    @Test
    @DisplayName("Rule 4.3: All JPA Entities must extend BaseEntity or BaseJunctionEntity")
    void allEntitiesShouldExtendBaseEntity() {
      // Documented design exceptions - these entities have legitimate
      // reasons to deviate from BaseEntity:
      //
      //   - Tenant                  : Root entity; cannot have a tenantId by definition
      //   - TradingPartnerRegistry  : Platform-wide registry; no tenant scope by design
      //   - EmployeeNumberSequence  : tenantId IS the @Id (per-tenant singleton counter)
      //   - BatchOverrideLog        : Append-only audit log; soft-delete/version semantics N/A
      //   - QualityDecision         : Append-only QC ledger; mutation/version semantics forbidden
      //   - QualityDecisionUnit     : Append-only population snapshot with a composite primary key
      //   - Lead                    : Tenant-independent marketing record; linked via nullable
      //                               trialTenantId and must survive tenant lifecycle events
      //   - LeadProfileSnapshot     : Append-only Lead-owned evidence; no tenant/soft-delete scope
      //   - UserDepartment          : Junction table with composite @IdClass key; incompatible with
      //                               BaseEntity @Id
      //   - DocumentNumberCounter   : Counter singleton; BaseEntity tenant/id semantics N/A
      //   - ProcessedEventEntry     : Durable event processing entry; BaseEntity semantics N/A
      //   - TaskLabelAssignment     : Minimal junction table; NOTE [X1] - intentional, no audit
      //                               trail needed
      //   - LoginIdentity           : Platform-level pre-auth principal; no tenant_id by design
      //   - Membership              : Platform-level identity→tenant link; tenant_id is a plain FK,
      //                               not BaseEntity's RLS isolation column
      //   - PendingSignup           : Pre-tenant signup row (SIGNUP-DEFER-1); global, no tenant_id
      //                               until the e-mail link builds the tenant

      ArchRule rule =
          classes()
              .that()
              .areAnnotatedWith(jakarta.persistence.Entity.class)
              .and()
              .haveSimpleNameNotContaining("Tenant")
              .and()
              .doNotHaveSimpleName("TradingPartnerRegistry")
              .and()
              .doNotHaveSimpleName("UserDepartment")
              .and()
              .doNotHaveSimpleName("DocumentNumberCounter")
              .and()
              .doNotHaveSimpleName("TaskLabelAssignment")
              .and()
              .doNotHaveSimpleName("EmployeeNumberSequence")
              .and()
              .doNotHaveSimpleName("BatchOverrideLog")
              .and()
              .doNotHaveSimpleName("QualityDecision")
              .and()
              .doNotHaveSimpleName("QualityDecisionUnit")
              .and()
              .doNotHaveSimpleName("Lead")
              .and()
              .doNotHaveSimpleName("LeadProfileSnapshot")
              .and()
              .doNotHaveSimpleName("ProcessedEventEntry")
              .and()
              .doNotHaveSimpleName("LoginIdentity")
              .and()
              .doNotHaveSimpleName("Membership")
              .and()
              .doNotHaveSimpleName("PendingSignup")
              .should()
              .beAssignableTo(
                  com.fabricmanagement.common.infrastructure.persistence.BaseEntity.class)
              .orShould()
              .beAssignableTo(
                  com.fabricmanagement.common.infrastructure.persistence.BaseJunctionEntity.class)
              .as(
                  "Rule 4.3: All @Entity classes must extend BaseEntity or BaseJunctionEntity. "
                      + "(documented design exceptions - see inline comments)");

      rule.check(allClasses);
    }
  }

  // ═══════════════════════════════════════════════════════════════════
  // Article 5: Security and Multi-Tenancy
  // ═══════════════════════════════════════════════════════════════════

  @Nested
  @DisplayName("Article 5 — Security")
  class SecurityTests {

    @Test
    @DisplayName("Rule 5.3: JWT parsing should only be done in the platform/auth module")
    void jwtParsingOnlyInAuthModule() {
      ArchRule rule =
          noClasses()
              .that()
              .resideOutsideOfPackages(
                  "com.fabricmanagement.platform.auth..",
                  "com.fabricmanagement.common.infrastructure.security..")
              .should()
              .dependOnClassesThat()
              .resideInAPackage("io.jsonwebtoken..")
              .as(
                  "Rule 5.3: JWT library should only be accessible from platform/auth and"
                      + " common/infrastructure/security modules");

      rule.check(allClasses);
    }
  }

  // ═══════════════════════════════════════════════════════════════════
  // Article 6: Naming Conventions
  // ═══════════════════════════════════════════════════════════════════

  @Nested
  @DisplayName("Article 6 — Naming Conventions")
  class NamingConventionTests {

    @Test
    @DisplayName("Rule 6.2: Controller classes must end with 'Controller' suffix")
    void controllersShouldEndWithController() {
      ArchRule rule =
          classes()
              .that()
              .resideInAPackage("..api.controller..")
              .or()
              .resideInAPackage("..api..")
              .and()
              .areAnnotatedWith(org.springframework.web.bind.annotation.RestController.class)
              .should()
              .haveSimpleNameEndingWith("Controller")
              .as("Rule 6.2: @RestController classes must end with 'Controller'");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("Rule 6.2: Service classes must end with an appropriate suffix")
    void servicesShouldEndWithService() {
      // Accepted suffixes: Service, Engine, Calculator, Processor,
      // Orchestrator, Facade, Listener, Job, Manager, Dispatcher, Resolver,
      // Evaluator, Impl (interface impl pattern)

      ArchRule rule =
          classes()
              .that()
              .resideInAPackage("..app..")
              .and()
              .areAnnotatedWith(org.springframework.stereotype.Service.class)
              .and()
              .haveSimpleNameNotEndingWith("Listener")
              .and()
              .haveSimpleNameNotEndingWith("Job")
              .and()
              .haveSimpleNameNotEndingWith("Engine")
              .and()
              .haveSimpleNameNotEndingWith("EngineImpl")
              .and()
              .haveSimpleNameNotEndingWith("Calculator")
              .and()
              .haveSimpleNameNotEndingWith("Processor")
              .and()
              .haveSimpleNameNotEndingWith("Orchestrator")
              .and()
              .haveSimpleNameNotEndingWith("Facade")
              .and()
              .haveSimpleNameNotEndingWith("Manager")
              .and()
              .haveSimpleNameNotEndingWith("Dispatcher")
              .and()
              .haveSimpleNameNotEndingWith("Resolver")
              .and()
              .haveSimpleNameNotEndingWith("Evaluator")
              .and()
              .haveSimpleNameNotEndingWith("Sender")
              .and()
              .haveSimpleNameNotEndingWith("Impl")
              .should()
              .haveSimpleNameEndingWith("Service")
              .as(
                  "Rule 6.2: @Service classes under app/ must end with"
                      + " an appropriate suffix (Service, Engine, Manager, etc.)");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("Rule 6.2: Repository classes must end with 'Repository' suffix")
    void repositoriesShouldEndWithRepository() {
      ArchRule rule =
          classes()
              .that()
              .resideInAPackage("..infra.repository..")
              .or()
              .resideInAPackage("..infra..")
              .and()
              .areAssignableTo(org.springframework.data.repository.Repository.class)
              .should()
              .haveSimpleNameEndingWith("Repository")
              .as("Rule 6.2: Repository interfaces must end with 'Repository'");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("Rule 6.4: Color partner aliases have no independently injectable repository")
    void colorPartnerCodesMustOnlyBeWrittenThroughTheirAggregateRoot() {
      ArchRule rule =
          classes()
              .that()
              .resideInAPackage("com.fabricmanagement.product.color.infra.repository..")
              .and()
              .areAssignableTo(org.springframework.data.repository.Repository.class)
              .should()
              .haveSimpleNameNotContaining("ColorPartnerCode")
              .as(
                  "Rule 6.4: ColorPartnerCode is an aggregate child and must not expose its own"
                      + " repository");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("Rule 6.2: Domain Events must end with 'Event' suffix")
    void domainEventsShouldEndWithEvent() {
      ArchRule rule =
          classes()
              .that()
              .areAssignableTo(com.fabricmanagement.common.infrastructure.events.DomainEvent.class)
              .and()
              .areNotAssignableFrom(
                  com.fabricmanagement.common.infrastructure.events.DomainEvent.class)
              .should()
              .haveSimpleNameEndingWith("Event")
              .as("Rule 6.2 + 8.2: DomainEvent subclasses must end with 'Event' suffix");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("Rule 6.3: 'infrastructure' package is only allowed under common/")
    void infrastructurePackageOnlyUnderCommon() {
      // ✅ CLEAN: All known violations fixed (2026-03-23):
      //   - platform/communication/infrastructure/ → infra/

      ArchRule rule =
          noClasses()
              .that()
              .resideOutsideOfPackage("com.fabricmanagement.common.infrastructure..")
              .should()
              .resideInAPackage("..infrastructure..")
              .as(
                  "Rule 6.3: 'infrastructure' package name is strictly reserved for"
                      + " common/infrastructure/. Other modules must use 'infra'.");

      rule.check(allClasses);
    }
  }

  // ═══════════════════════════════════════════════════════════════════
  // Article 8: Domain Event Standards
  // ═══════════════════════════════════════════════════════════════════

  @Nested
  @DisplayName("Article 8 — Domain Event Standards")
  class DomainEventTests {

    @Test
    @DisplayName("Rule 8.1: All domain events must extend DomainEvent base class")
    void allEventsInEventPackageShouldExtendDomainEvent() {
      // ✅ CLEAN: All known violations fixed (2026-03-31):
      //   - CostVarianceDetectedEvent
      //   - GoodsReceiptConfirmedEvent
      //   - InventoryTransactionCreatedEvent
      //   - BatchLineageCreatedEvent
      //   - BatchLineageDeletedEvent
      //   - MinStockAlertEvent & ReturnRateExceededEvent were false positives (already extended
      // DomainEvent)

      ArchRule rule =
          classes()
              .that()
              .resideInAPackage("..domain.event..")
              .and()
              .haveSimpleNameEndingWith("Event")
              .should()
              .beAssignableTo(com.fabricmanagement.common.infrastructure.events.DomainEvent.class)
              .as(
                  "Rule 8.1: Event classes under domain/event/ must extend"
                      + " the DomainEvent base class."
                      + " (0 frozen violations)");

      rule.check(allClasses);
    }
  }

  // ═══════════════════════════════════════════════════════════════════
  // Article 15: Durable Event Standards
  // ═══════════════════════════════════════════════════════════════════

  @Nested
  @DisplayName("Article 15 — Durable Event Standards")
  class DurableEventTests {

    @Test
    @DisplayName(
        "Rule 15.1: Durable-set listener classes must use @ApplicationModuleListener instead of"
            + " @TransactionalEventListener(AFTER_COMMIT)")
    void durableSetMustUseDurableAnnotation() {
      // PERMANENT: notification.hub is best-effort due to external side effects (emails/SMS).
      // Applying durable pattern here would risk duplicate notifications on retries.
      ArchRule rule =
          noMethods()
              .that()
              .areDeclaredInClassesThat()
              .resideInAPackage("..app.listener..")
              .and()
              .areDeclaredInClassesThat()
              .resideOutsideOfPackage("com.fabricmanagement.notification.hub..")
              .should(
                  new com.tngtech.archunit.lang.ArchCondition<
                      com.tngtech.archunit.core.domain.JavaMethod>(
                      "not use @TransactionalEventListener with AFTER_COMMIT phase") {
                    @Override
                    public void check(
                        com.tngtech.archunit.core.domain.JavaMethod method,
                        com.tngtech.archunit.lang.ConditionEvents events) {
                      if (method.isAnnotatedWith(
                          org.springframework.transaction.event.TransactionalEventListener.class)) {
                        org.springframework.transaction.event.TransactionalEventListener
                            annotation =
                                method.getAnnotationOfType(
                                    org.springframework.transaction.event.TransactionalEventListener
                                        .class);
                        if (annotation.phase()
                            == org.springframework.transaction.event.TransactionPhase
                                .AFTER_COMMIT) {
                          events.add(
                              com.tngtech.archunit.lang.SimpleConditionEvent.violated(
                                  method,
                                  "Method "
                                      + method.getFullName()
                                      + " uses AFTER_COMMIT (default). Use"
                                      + " @ApplicationModuleListener instead."));
                        }
                      }
                    }
                  })
              .as(
                  "Rule 15.1: Durable event pattern mandates @ApplicationModuleListener over"
                      + " @TransactionalEventListener(AFTER_COMMIT) for cross-module integration");

      rule.check(allClasses);
    }
  }

  // ═══════════════════════════════════════════════════════════════════
  // Article 11: Platform Module Special Rules
  // ═══════════════════════════════════════════════════════════════════

  @Nested
  @DisplayName("Article 11 — Platform Module")
  class PlatformModuleTests {

    @Test
    @DisplayName("Rule 11.2: Domain modules can depend on platform, not vice versa")
    void platformShouldNotDependOnDomainModules() {
      // Documented design exceptions - 6 platform sub-modules with legitimate domain coupling:
      //
      // [E1] platform.user - Implements approval module ports (UserTrustLevelPort,
      //      ApproverRecipientPort, UserTrustMutationPort) and subscribes to human employee
      //      domain events (EmployeeTerminatedEvent, EmployeeUpdatedEvent) for cache
      //      invalidation. Also implements NotificationUserQueryService. All cross-domain
      //      access is done via ports/adapters or event listeners - not direct service calls.
      //      NOTE: UserTrustLevel enum moved to common.infrastructure.user - User entity
      //      no longer imports approval.domain directly; coupling is purely adapter-level.
      //
      // [E2] platform.admin - Platform-wide administrative operations require cross-domain
      //      visibility for tenant module management and health checks. Exception preserved
      //      as architectural guardrail for any future admin-to-domain interactions.
      //
      // [E3] platform.ai - AIToolRegistry aggregates AIToolProvider implementations
      //      contributed by each domain module. Cross-domain tool discovery is the core
      //      responsibility of this module; without it the AI cannot operate on domain data.
      //      See AGENTS.md Section 17 for the cross-module decoupling pattern.
      //
      // [E4] platform.tradingpartner - TradingPartner entity embeds OfflineMetadata (offline
      //      sync capability). Certification services reference FiberCertification from
      //      product definitions via FiberCertificationQueryService (QueryService pattern -
      //      @ManyToOne already crosses module boundary at JPA level).
      //
      // [E5] platform.organization - OrganizationCertification references FiberCertification
      //      from product definitions for fiber standard validation (same @ManyToOne
      //      coupling as tradingpartner; QueryService pattern applied in Grup B refactoring).
      //
      // [E6] platform.auth - Authentication context resolution may require domain-level
      //      permission lookup and tenant-scoped resource access checks. Exception reserved
      //      as architectural boundary for auth-to-domain interactions.
      //
      // See AGENTS.md Section 17 for design patterns governing these exceptions.

      ArchRule rule =
          noClasses()
              .that()
              .resideInAPackage("com.fabricmanagement.platform..")
              .and()
              .resideOutsideOfPackage("com.fabricmanagement.platform.user..") // [E1]
              .and()
              .resideOutsideOfPackage("com.fabricmanagement.platform.admin..") // [E2]
              .and()
              .resideOutsideOfPackage("com.fabricmanagement.platform.ai..") // [E3]
              .and()
              .resideOutsideOfPackage("com.fabricmanagement.platform.tradingpartner..") // [E4]
              .and()
              .resideOutsideOfPackage("com.fabricmanagement.platform.organization..") // [E5]
              .and()
              .resideOutsideOfPackage("com.fabricmanagement.platform.auth..") // [E6]
              .should()
              .dependOnClassesThat()
              .resideInAnyPackage(
                  "com.fabricmanagement.production..",
                  "com.fabricmanagement.sales..",
                  "com.fabricmanagement.procurement..",
                  "com.fabricmanagement.flowboard..",
                  "com.fabricmanagement.human..",
                  "com.fabricmanagement.inventory..",
                  "com.fabricmanagement.costing..",
                  "com.fabricmanagement.finance..",
                  "com.fabricmanagement.logistics..",
                  "com.fabricmanagement.notification..",
                  "com.fabricmanagement.offline..",
                  "com.fabricmanagement.analytics..")
              .as(
                  "Rule 11.2: Platform modules must not depend on domain modules"
                      + " (one-way dependency only)."
                      + " (6 documented exceptions: user[E1], admin[E2], ai[E3],"
                      + " tradingpartner[E4], organization[E5], auth[E6])");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("Rule 11.2b: the live channel engine depends on no domain module and no auth code")
    void platformRealtimeShouldStayDomainAgnostic() {
      // CEDIT-05: platform/realtime owns the stream lifecycle only. Each consuming module
      // implements LiveRevisionSource and brings its own authorised entry point; the engine
      // receives a verified LiveActor and never imports sales (or any domain) or platform/auth.
      ArchRule rule =
          noClasses()
              .that()
              .resideInAPackage("com.fabricmanagement.platform.realtime..")
              .should()
              .dependOnClassesThat()
              .resideInAnyPackage(
                  "com.fabricmanagement.sales..",
                  "com.fabricmanagement.production..",
                  "com.fabricmanagement.procurement..",
                  "com.fabricmanagement.flowboard..",
                  "com.fabricmanagement.human..",
                  "com.fabricmanagement.inventory..",
                  "com.fabricmanagement.costing..",
                  "com.fabricmanagement.finance..",
                  "com.fabricmanagement.logistics..",
                  "com.fabricmanagement.notification..",
                  "com.fabricmanagement.offline..",
                  "com.fabricmanagement.analytics..",
                  "com.fabricmanagement.approval..",
                  "com.fabricmanagement.product..",
                  "com.fabricmanagement.platform.auth..")
              .as(
                  "Rule 11.2b: platform/realtime must not depend on domain modules or platform/auth"
                      + " (consumers implement its port)");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("Rule 11.3: platform/user must not depend on human except event listeners")
    void platformUserShouldNotImportHumanDirectly() {
      ArchRule rule =
          noClasses()
              .that()
              .resideInAPackage("com.fabricmanagement.platform.user..")
              .and()
              .haveSimpleNameNotEndingWith("EventListener")
              .and()
              .doNotHaveSimpleName("UserCacheInvalidationService")
              .should()
              .dependOnClassesThat()
              .resideInAPackage("com.fabricmanagement.human..")
              .as(
                  "Rule 11.3: platform/user uses ports/adapters for employee data; human imports"
                      + " are limited to Employee*Event listeners and cache invalidation");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("Rule 11.4: platform/ai must not access production infrastructure directly")
    void aiModuleShouldNotAccessProductionInfrastructure() {
      ArchRule rule =
          noClasses()
              .that()
              .resideInAPackage("com.fabricmanagement.platform.ai..")
              .should()
              .dependOnClassesThat()
              .resideInAPackage("com.fabricmanagement.production..infra..")
              .as(
                  "Rule 11.4: platform/ai must not access production infrastructure directly"
                      + " (repositories, entities); it must use facades or AIToolRegistry.");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("ADR-0012 D6: platform/ai declares tool schemas without product imports")
    void aiModuleShouldNotDependOnProduct() {
      ArchRule rule =
          noClasses()
              .that()
              .resideInAPackage("com.fabricmanagement.platform.ai..")
              .should()
              .dependOnClassesThat()
              .resideInAPackage("com.fabricmanagement.product..")
              .as(
                  "ADR-0012 D6: platform/ai may name product tools but must discover their"
                      + " implementations through AIToolProvider");

      rule.check(allClasses);
    }
  }

  // ═══════════════════════════════════════════════════════════════════
  // Article 1: Module Boundaries — common/infrastructure scope check
  // ═══════════════════════════════════════════════════════════════════

  @Nested
  @DisplayName("Article 1 — Module Boundaries")
  class ModuleBoundaryTests {

    @Test
    @DisplayName("Rule 1.3: common/infrastructure should not contain business logic")
    void commonInfrastructureShouldNotContainBusinessLogic() {
      ArchRule rule =
          noClasses()
              .that()
              .resideInAPackage("com.fabricmanagement.common.infrastructure..")
              .should()
              .beAnnotatedWith(org.springframework.stereotype.Service.class)
              .as(
                  "Rule 1.3: common/infrastructure/ only contains framework-level infrastructure,"
                      + " and must not house any @Service classes");

      rule.check(allClasses);
    }
  }

  // ═══════════════════════════════════════════════════════════════════
  // Article 13: Cross-Module Infrastructure Isolation
  // ═══════════════════════════════════════════════════════════════════

  @Nested
  @DisplayName("Article 13 — Cross-Module Infrastructure Isolation")
  class CrossModuleInfrastructureIsolationTests {

    @Test
    @DisplayName("ADR-0012 D6: product only depends on product, common, and platform")
    void productShouldOnlyDependOnAllowedFirstPartyModules() {
      ArchRule rule =
          classes()
              .that()
              .resideInAPackage("com.fabricmanagement.product..")
              .should()
              .onlyDependOnClassesThat(
                  resideInAnyPackage(
                          "com.fabricmanagement.product..",
                          "com.fabricmanagement.common..",
                          "com.fabricmanagement.platform..")
                      .or(resideOutsideOfPackage("com.fabricmanagement..")))
              .as(
                  "ADR-0012 D6: product definitions may only depend on product, common, platform,"
                      + " or third-party classes");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("ADR-0012 D6: product infrastructure is private to product")
    void noModuleShouldAccessProductInfra() {
      ArchRule rule =
          noClasses()
              .that()
              .resideOutsideOfPackage("com.fabricmanagement.product..")
              .should()
              .dependOnClassesThat()
              .resideInAPackage("com.fabricmanagement.product..infra..")
              .as(
                  "ADR-0012 D6: modules outside product must use product facades, query services,"
                      + " or ports instead of product repositories");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("ADR-0012 D7: legacy iwm package must not exist")
    void legacyIwmPackageShouldNotExist() {
      ArchRule rule =
          noClasses()
              .should()
              .resideInAPackage("com.fabricmanagement.iwm..")
              .as(
                  "ADR-0012 D7: inventory is the canonical warehouse-management package;"
                      + " the legacy iwm package must not be recreated");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("ADR-0012 D3: legacy production.execution package must not exist")
    void legacyProductionExecutionPackageShouldNotExist() {
      ArchRule rule =
          noClasses()
              .should()
              .resideInAPackage("com.fabricmanagement.production.execution..")
              .as(
                  "ADR-0012 D3: the production execution engine belongs under production.core;"
                      + " the legacy production.execution package must not be recreated");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("LOT-REG-1: TwistConversion exists exactly once and is product-owned")
    void twistConversionShouldBeProductOwned() {
      Set<JavaClass> matches =
          allClasses.stream()
              .filter(javaClass -> javaClass.getSimpleName().equals("TwistConversion"))
              .collect(Collectors.toSet());

      assertThat(matches).hasSize(1);
      assertThat(matches.iterator().next().getPackageName())
          .isEqualTo("com.fabricmanagement.product.core.domain.registry.policy");
    }

    @Test
    @DisplayName("ADR-0012 D10: production core must not depend on process plug-ins")
    void productionCoreShouldNotDependOnProcessModules() {
      Set<String> processPackages = productionProcessPackages();

      ArchRule rule =
          noClasses()
              .that()
              .resideInAPackage("com.fabricmanagement.production.core..")
              .should()
              .dependOnClassesThat()
              .resideInAnyPackage(processPackages.toArray(String[]::new))
              .as(
                  "ADR-0012 D10: production.core defines the plug-in contract and must not depend"
                      + " on process implementations");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("ADR-0012 D10: production process plug-ins must not depend on each other")
    void productionProcessModulesShouldNotDependOnEachOther() {
      Set<String> processPackages = productionProcessPackages();

      for (String processPackage : processPackages) {
        String[] otherProcessPackages =
            processPackages.stream()
                .filter(candidate -> !candidate.equals(processPackage))
                .toArray(String[]::new);
        ArchRule rule =
            noClasses()
                .that()
                .resideInAPackage(processPackage)
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(otherProcessPackages)
                .as(
                    "ADR-0012 D10: process plug-ins may depend on production.core but never on"
                        + " another process plug-in");

        rule.check(allClasses);
      }
    }

    private Set<String> productionProcessPackages() {
      String productionPrefix = "com.fabricmanagement.production.";
      return allClasses.stream()
          .filter(javaClass -> !javaClass.isInterface())
          .filter(javaClass -> javaClass.isAssignableTo(ProcessSpecsContribution.class))
          .map(JavaClass::getPackageName)
          .map(packageName -> packageName.substring(productionPrefix.length()))
          .map(relativePackage -> relativePackage.substring(0, relativePackage.indexOf('.')))
          .map(processName -> productionPrefix + processName + "..")
          .collect(Collectors.toCollection(TreeSet::new));
    }

    @Test
    @DisplayName("Rule 13.1: No outside module may access platform's infra layer")
    void noModuleShouldAccessPlatformInfra() {
      ArchRule rule =
          noClasses()
              .that()
              .resideOutsideOfPackage("com.fabricmanagement.platform..")
              .and()
              .resideOutsideOfPackage("com.fabricmanagement.common..")
              .should()
              .dependOnClassesThat()
              .resideInAPackage("com.fabricmanagement.platform..infra..")
              .as(
                  "Rule 13.1: No outside module may access platform's infra layer. "
                      + "(0 frozen violations)");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("Rule 13.2: No outside module may access production's infra layer")
    void noModuleShouldAccessProductionInfra() {
      ArchRule rule =
          noClasses()
              .that()
              .resideOutsideOfPackage("com.fabricmanagement.production..")
              .should()
              .dependOnClassesThat()
              .resideInAPackage("com.fabricmanagement.production..infra..")
              .as(
                  "Rule 13.2: No outside module may access production's infra layer. "
                      + "(0 frozen violations)");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("YARN-1D G3: designation provenance priority stays product-owned")
    void designationProvenancePolicyShouldOnlyBeReferencedFromProductYarn() {
      ArchRule rule =
          noClasses()
              .that()
              .resideOutsideOfPackage("com.fabricmanagement.product.yarn..")
              .should()
              .dependOnClassesThat()
              .haveSimpleName("DesignationProvenancePolicy")
              .as("YARN-1D G3: adapters provide provenance data; only product/yarn may rank it");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("Rule 13.3: No outside module may access notification's infra layer")
    void noModuleShouldAccessNotificationInfra() {
      ArchRule rule =
          noClasses()
              .that()
              .resideOutsideOfPackage("com.fabricmanagement.notification..")
              .should()
              .dependOnClassesThat()
              .resideInAPackage("com.fabricmanagement.notification..infra..")
              .as(
                  "Rule 13.3: No outside module may access notification's infra layer. "
                      + "(0 frozen violations)");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("Rule 13.4: No outside module may access procurement's infra layer")
    void noModuleShouldAccessProcurementInfra() {
      ArchRule rule =
          noClasses()
              .that()
              .resideOutsideOfPackage("com.fabricmanagement.procurement..")
              .should()
              .dependOnClassesThat()
              .resideInAPackage("com.fabricmanagement.procurement..infra..")
              .as(
                  "Rule 13.4: No outside module may access procurement's infra layer. "
                      + "(0 frozen violations)");

      rule.check(allClasses);
    }
  }

  // ═══════════════════════════════════════════════════════════════════
  // Article 12: WorkOrder Bounded Context Isolation
  // ═══════════════════════════════════════════════════════════════════

  @Nested
  @DisplayName("Article 12 — WorkOrder Bounded Context Isolation")
  class WorkOrderBoundedContextTests {

    @Test
    @DisplayName("Rule 12.1: sales must not depend on production app or infra layers")
    void salesShouldNotDependOnProductionImplementation() {
      ArchRule rule =
          noClasses()
              .that()
              .resideInAPackage("com.fabricmanagement.sales..")
              .should()
              .dependOnClassesThat()
              .resideInAnyPackage(
                  "com.fabricmanagement.production..app..",
                  "com.fabricmanagement.production..infra..")
              .as(
                  "Rule 12.1: sales must use ProductionOrderPort — direct"
                      + " WorkOrderService/repository import forbidden");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("Rule 12.2: production must not depend on approval app layer directly")
    void productionShouldNotDependOnApprovalAppLayer() {
      ArchRule rule =
          noClasses()
              .that()
              .resideInAPackage("com.fabricmanagement.production..")
              .and()
              .haveSimpleNameNotEndingWith("EventListener")
              .should()
              .dependOnClassesThat()
              .resideInAPackage("com.fabricmanagement.approval.app..")
              .as(
                  "Rule 12.2: production must use ApprovalPort from common — direct"
                      + " ApprovalGuardService import forbidden (event listeners exempt)");

      rule.check(allClasses);
    }

    @Test
    @DisplayName("Rule 12.3: approval must not access platform.user infrastructure directly")
    void approvalShouldNotAccessPlatformUserInfrastructure() {
      ArchRule rule =
          noClasses()
              .that()
              .resideInAPackage("com.fabricmanagement.approval..")
              .should()
              .dependOnClassesThat()
              .resideInAPackage("com.fabricmanagement.platform.user.infra..")
              .as(
                  "Rule 12.3: approval must use UserTrustLevelPort — direct UserRepository import"
                      + " forbidden");

      rule.check(allClasses);
    }
  }

  // ═══════════════════════════════════════════════════════════════════
  // Article 14: RLS System Chokepoint Access Control
  // ═══════════════════════════════════════════════════════════════════

  @Nested
  @DisplayName("Article 14 — RLS System Chokepoint")
  class RlsSystemChokepointTests {

    @Test
    @DisplayName("Rule 14.1: SystemTransactionExecutor only accessible from whitelist")
    void systemTransactionExecutorOnlyFromWhitelist() {
      // Whitelist (ADR-001 Karar 9):
      //
      //   - TenantSystemService         : Cross-tenant yönetim (admin, onboarding, tenant CRUD)
      //   - TenantService               : Self-tenant okuma (tenant tablosu self-row RLS'ye tabi)
      //   - TenantClonerService          : Onboarding: TEMPLATE→Yeni tenant klon
      //   - PlaygroundTTLReaperService   : Scheduled job: süresi dolan playground tenant'ları
      // temizle
      //   - TrialLifecycleService        : Scheduled job: registered trial expiry/activity
      // maintenance
      //   - TenantTransactionalPurgeService : Go-real purge, atomic tenant-scoped seed/data wipe
      //   - TenantQueryAdapter           : Port/Adapter: tenant lookup (auth, event yolu)
      //   - CloneTemplateRolesStep       : Onboarding: TEMPLATE rollerini yeni tenant'a kopyala
      //   - LoginIdentityBackfillRunner  : IDENTITY-1 startup backfill from RLS source tables
      //   - PropertyDefinitionBackfillRunner : LOT-REG-1 system registry propagation to tenants
      //   - YarnLegacyBackfillRunner    : YARN-1D tenant enumeration before RLS-true backfill
      //   - YarnBlankDesignationRemediationRunner : YARN-1E convergent tenant remediation
      //   - QuoteApprovalService         : Public quote token→tenant lookup before tenant context
      //   - PublicOrderApprovalService   : Public order approval link→tenant lookup, same pattern
      //   - QuoteRetentionPurgeJob       : Scheduled sales retention purge across tenant data
      //   - BatchLotQuantityIntentExpiryJob : Scheduled lot-intent expiry across tenants
      //   - SalesOrderEditRetentionJob   : CEDIT-03 scheduled cleanup of expired edit bases and old
      // save receipts across tenants; explicit tenant_id filter, never the order or its history
      //   - LiveEditSessionRetentionJob  : CEDIT-06 scheduled cleanup of ended edit sessions
      // (presence rows) across tenants; explicit tenant_id filter, never a business record
      //   - LiveEditLeaseRetentionJob    : CEDIT-07 scheduled cleanup of ended field-lease rows
      // across tenants; explicit tenant_id filter, never a business record or field history
      //   - OwnershipAssignmentReconciliationMonitor : Scheduled cross-tenant ownership
      // reconciliation
      //   - CatalogueSourceReader        : TASK-TEMPLATE-TENANCY-1 read-only catalogue source read
      // (golden-template / playground source are other tenants); explicit tenant_id filter
      //   - NotificationQueueScanner     : Scheduled hub queue worker: due rows across tenants
      //   - OrganizationTaxIdLookup      : TD-17 signup duplicate check: does any tenant already
      // have this tax ID; read-only EXISTS on one column, returns only yes or no
      //   - FiberRequestTenantLocator    : Platform fibre-request queue: which tenant each request
      // belongs to and the queue order; reads only id and tenant_id, the request itself is read and
      // decided in its own tenant
      //   - SystemDataSourceConfig       : Altyapı: DataSource bean konfigürasyonu
      //   - SystemTransactionExecutor    : Self-reference (class itself)

      ArchRule rule =
          noClasses()
              .that()
              .doNotHaveSimpleName("TenantSystemService")
              .and()
              .doNotHaveSimpleName("TenantService")
              .and()
              .doNotHaveSimpleName("TenantClonerService")
              .and()
              .doNotHaveSimpleName("PlaygroundTTLReaperService")
              .and()
              .doNotHaveSimpleName("TrialLifecycleService")
              .and()
              .doNotHaveSimpleName("TenantTransactionalPurgeService")
              .and()
              .doNotHaveSimpleName("TenantQueryAdapter")
              .and()
              .doNotHaveSimpleName("CloneTemplateRolesStep")
              .and()
              .doNotHaveSimpleName("SystemDataSourceConfig")
              .and()
              .doNotHaveSimpleName("PermissionTemplateBackfillRunner")
              .and()
              .doNotHaveSimpleName("LoginIdentityBackfillRunner")
              .and()
              .doNotHaveSimpleName("PropertyDefinitionBackfillRunner")
              .and()
              .doNotHaveSimpleName("YarnLegacyBackfillRunner")
              .and()
              .doNotHaveSimpleName("YarnBlankDesignationRemediationRunner")
              .and()
              .doNotHaveSimpleName("QuoteApprovalService")
              .and()
              .doNotHaveSimpleName("PublicOrderApprovalService")
              .and()
              .doNotHaveSimpleName("QuoteRetentionPurgeJob")
              .and()
              .doNotHaveSimpleName("BatchLotQuantityIntentExpiryJob")
              .and()
              .doNotHaveSimpleName("SalesOrderEditRetentionJob")
              .and()
              .doNotHaveSimpleName("LiveEditSessionRetentionJob")
              .and()
              .doNotHaveSimpleName("LiveEditLeaseRetentionJob")
              .and()
              .doNotHaveSimpleName("OwnershipAssignmentReconciliationMonitor")
              .and()
              // The outbox worker is a @Scheduled job with no ambient tenant. Under RLS its
              // tenant-scoped query matched nothing, so 80 emails sat PENDING while the worker
              // reported an empty queue. It reads its due list as fabric_system, then processes
              // each row inside that row's own tenant context.
              .doNotHaveSimpleName("EmailOutboxService")
              .and()
              // The notification queue worker is the same kind of job and had the same blindness:
              // it read its queue through JPA on a thread with no tenant and never saw a row. The
              // scanner reads only the identities of due rows (id, tenant, event type) as
              // fabric_system; each row is then processed inside its own tenant context.
              .doNotHaveSimpleName("NotificationQueueScanner")
              .and()
              // TD-17: the public signup has no tenant, so "does any other tenant already have this
              // company" can only be asked as the system role. One EXISTS on one column; it returns
              // yes or no and never a row.
              .doNotHaveSimpleName("OrganizationTaxIdLookup")
              .and()
              // The platform reviews every company's fibre requests from its own tenant. Only the
              // id,
              // the tenant and the queue order are read as the system role; each request is then
              // read and decided in its own tenant under row-level security.
              .doNotHaveSimpleName("FiberRequestTenantLocator")
              .and()
              // TASK-TEMPLATE-TENANCY-1: reads another tenant's keyed task templates (golden or the
              // playground source), read-only, filtered by tenant_id. Target writes stay on
              // fabric_app (onboarding / backfill) or inside the clone's own system transaction.
              .doNotHaveSimpleName("CatalogueSourceReader")
              .and()
              .doNotHaveSimpleName("SystemTransactionExecutor")
              .should()
              .dependOnClassesThat()
              .haveSimpleName("SystemTransactionExecutor")
              .as(
                  "Rule 14.1: SystemTransactionExecutor is a privileged BYPASSRLS chokepoint. "
                      + "Only whitelisted system/admin/scheduler classes may import it. "
                      + "See ADR-001 Karar 9 for the whitelist and rationale.");

      rule.check(allClasses);
    }
  }
}
