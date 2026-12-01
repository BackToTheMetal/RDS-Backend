package testbed.server;

import jetbrains.mps.core.tool.environment.util.LogInitializer;
import jetbrains.mps.project.Project;
import jetbrains.mps.smodel.Language;
import jetbrains.mps.smodel.adapter.structure.MetaAdapterFactory;
import jetbrains.mps.tool.environment.EnvironmentConfig;
import jetbrains.mps.tool.environment.MpsEnvironment;
import org.jetbrains.mps.openapi.model.SModel;
import org.jetbrains.mps.openapi.model.SNode;
import org.jetbrains.mps.openapi.language.SConcept;
import org.jetbrains.mps.openapi.language.SLanguage;
import org.jetbrains.mps.openapi.module.SRepository;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import testbed.shared.MemoryModel;
import testbed.shared.ModelTree;

import static testbed.shared.NodeCodec.*;
import static testbed.shared.Wire.*;

final class AgreementRuntime implements AutoCloseable {
    static final String AGREEMENT = "jetbrains.mps.samples.agreementLanguage";
    static final String FORMULA = "jetbrains.mps.samples.formulaLanguage";
    static final String DECLARATIONS = AGREEMENT + ".declarations";
    static final String SANDBOX = "postingrules.agreement";

    private final MpsEnvironment environment;
    private final Project project;
    final SRepository repository;
    final List<SLanguage> languages;
    final List<SConcept> concepts;
    final SModel declarations;
    private final Map<String, Node> templates;

    AgreementRuntime(Path sample) {
        Path projectPath = sample.toAbsolutePath().normalize();
        if (!Files.isRegularFile(projectPath.resolve(".mps/modules.xml"))) {
            throw new IllegalArgumentException("Set AGREEMENT_HOME to the Agreement sample project directory.");
        }
        try {
            LogInitializer.init();
        } catch (Exception e) {
            throw new IllegalStateException("Could not initialize MPS logging", e);
        }
        var config = EnvironmentConfig.emptyConfig().withBootstrapLibraries().withCorePlugin().withJavaPlugin();
        environment = new MpsEnvironment(config);
        environment.init();
        project = environment.openProject(projectPath.toFile());
        repository = project.getRepository();
        languages = read(() -> project.getProjectModules(Language.class).stream()
                .map(module -> MetaAdapterFactory.getLanguage(module.getModuleReference()))
                .filter(language -> List.of(AGREEMENT, FORMULA).contains(language.getQualifiedName())).toList());
        declarations = read(() -> model(DECLARATIONS));
        templates = read(() -> {
            Map<String, Node> result = new HashMap<>();
            for (SNode root : model(SANDBOX).getRootNodes()) result.put(label(root), encode(root));
            if (!result.keySet().containsAll(List.of("Regular", "LowPay"))) {
                throw new IllegalStateException("The sample sandbox must contain the Regular and LowPay Plan roots.");
            }
            return Map.copyOf(result);
        });
        concepts = read(() -> {
            List<SConcept> result = new ArrayList<>();
            for (var language : languages) {
                for (var concept : language.getConcepts()) {
                    if (concept instanceof SConcept concrete && !concrete.isAbstract()) result.add(concrete);
                }
            }
            if (languages.size() != 2 || result.isEmpty()) throw new IllegalStateException("Build the Agreement and Formula languages before starting the testbed.");
            return result.stream().sorted(Comparator.comparing(SConcept::getName)).toList();
        });
    }

    <T> T read(Supplier<T> work) {
        return repository.getModelAccess().computeReadAction(() -> run(work)).unwrap();
    }

    <T> T write(Supplier<T> work) {
        return repository.getModelAccess().computeWriteAction(() -> run(work)).unwrap();
    }

    private record Outcome<T>(T value, RuntimeException error) {
        T unwrap() {
            if (error != null) throw error;
            return value;
        }
    }

    private static <T> Outcome<T> run(Supplier<T> work) {
        try { return new Outcome<>(work.get(), null); }
        catch (Problem | IllegalArgumentException e) { return new Outcome<>(null, e); }
    }

    String probe() {
        return write(() -> {
            var first = revision(newRepository("Probe"));
            var second = revision(persistence().asString(first.model.getReference()));
            try {
                ModelTree.load(first.model, new Root("Examples", plan(first.model, "Regular", "Regular")));
                ModelTree.load(first.model, new Root("Examples", plan(first.model, "LowPay", "LowPay")));
                var before = ModelTree.snapshot(first.model);
                for (var root : before) ModelTree.load(second.model, root);
                if (!before.equals(ModelTree.snapshot(second.model))) throw new IllegalStateException("The Agreement round trip changed the model.");
                for (var root : second.model.getRootNodes()) checkReferences(root);
                return "Created and reloaded Regular and LowPay in MPS with " + concepts.size() + " concrete concepts and resolved references.";
            } finally {
                first.close();
                second.close();
            }
        });
    }

    private void checkReferences(SNode node) {
        for (var ref : node.getReferences()) {
            if (ref.getTargetNode() == null) throw new IllegalStateException("Sample reference did not resolve: " + ref);
        }
        node.getChildren().forEach(this::checkReferences);
    }

    Repository newRepository(String name) {
        String id = java.util.UUID.randomUUID().toString();
        var module = persistence().createModuleReference(persistence().createModuleId(id), "testbed.agreement." + id.replace('-', '_'));
        var model = persistence().createModelReference(module, persistence().createModelId("r:" + id), module.getModuleName() + ".plans");
        return new Repository(id, name, persistence().asString(model));
    }

    RevisionModel revision(Repository repo) { return revision(repo.model()); }

    RevisionModel revision(String modelRef) {
        var view = new RevisionModel(repository, persistence().createModelReference(modelRef));
        for (var language : languages) view.model.addLanguage(language);
        view.model.addModelImport(declarations.getReference());
        return view;
    }

    Node plan(MemoryModel model, String template, String name) {
        Node source = templates.get(template);
        if (source == null) throw new IllegalArgumentException("Choose the Regular or LowPay Plan template.");
        Map<String, String> ids = new HashMap<>();
        issueIds(model, source, ids);
        Node copy = remap(source, ids);
        List<Property> properties = new ArrayList<>(copy.properties());
        properties.removeIf(property -> property.feature().equals(feature(NAME)));
        properties.add(new Property(feature(NAME), name));
        return new Node(copy.id(), copy.concept(), properties, copy.references(), copy.children());
    }

    private void issueIds(MemoryModel model, Node source, Map<String, String> ids) {
        ids.put(source.id(), id(model.createNode(concept(source.concept()))));
        for (var child : source.children()) issueIds(model, child.node(), ids);
    }

    private static Node remap(Node node, Map<String, String> ids) {
        List<Association> references = node.references().stream().map(ref -> {
            Target target = ref.target();
            if (target.model() == null && ids.containsKey(target.node())) {
                target = new Target(null, ids.get(target.node()), target.hint());
            }
            return new Association(ref.feature(), target);
        }).toList();
        List<Child> children = node.children().stream().map(child -> new Child(child.role(), remap(child.node(), ids))).toList();
        return new Node(ids.get(node.id()), node.concept(), node.properties(), references, children);
    }

    SModel model(String qualifiedName) {
        for (var module : repository.getModules()) {
            for (var model : module.getModels()) {
                if (model.getName().getValue().equals(qualifiedName)) return model;
            }
        }
        throw new IllegalStateException("MPS could not load " + qualifiedName + " from the Agreement sample project.");
    }

    @Override
    public void close() {
        environment.closeProject(project);
        environment.dispose();
    }
}
