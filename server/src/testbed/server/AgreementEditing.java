package testbed.server;

import jetbrains.mps.core.aspects.constraints.rules.kinds.CanBeAncestorContext;
import jetbrains.mps.core.aspects.constraints.rules.kinds.CanBeRootContext;
import jetbrains.mps.core.aspects.constraints.rules.kinds.ContainmentContext;
import jetbrains.mps.scope.Scope;
import jetbrains.mps.smodel.constraints.ConstraintsCanBeFacade;
import jetbrains.mps.smodel.constraints.ModelConstraints;
import jetbrains.mps.smodel.language.ConceptRegistry;
import org.jetbrains.mps.openapi.language.SConcept;
import org.jetbrains.mps.openapi.language.SContainmentLink;
import org.jetbrains.mps.openapi.language.SProperty;
import org.jetbrains.mps.openapi.language.SReferenceLink;
import org.jetbrains.mps.openapi.language.SType;
import org.jetbrains.mps.openapi.model.SNode;
import testbed.shared.MemoryModel;
import testbed.shared.ModelTree;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import static testbed.shared.NodeCodec.*;
import static testbed.shared.Wire.*;

final class AgreementEditing {
    record PropertyField(Feature feature, String value) {}
    record ReferenceField(Feature feature, Target target, boolean resolved, String label) {}
    record TargetChoice(Target target, String label, String concept) {}
    record Containment(Feature role, List<Feature> concepts) {}
    record Details(String id, String label, Feature concept, List<PropertyField> properties,
                   List<ReferenceField> references, List<Containment> children) {}

    private final AgreementRuntime runtime;
    AgreementEditing(AgreementRuntime runtime) { this.runtime = runtime; }

    Edit rootLocalEdit(SNode node, Edit edit) {
        if (edit.kind().equals("folder")) {
            return node.getParent() == null && ModelTree.hasDefaultPropertyAccess(node, PACKAGE)
                    ? Edit.folder(id(node), folder(edit.folder())) : null;
        }
        SProperty property = findProperty(node.getConcept(), edit.feature());
        if ((node.getParent() == null && PACKAGE.equals(property)) || !ModelTree.hasDefaultPropertyAccess(node, property)) return null;
        validateValue(null, property, edit.value());
        return Edit.property(id(node), feature(property), edit.value());
    }

    Edit normalize(MemoryModel model, Edit edit) {
        if (edit == null || edit.kind() == null) throw new IllegalArgumentException("Each edit requires a kind.");
        return switch (edit.kind()) {
            case "copyPlan" -> Edit.add(null, null, null, runtime.plan(model, edit.node(), required(edit.value(), "Plan name", 200)), folder(edit.folder()));
            case "createChild" -> {
                var type = knownConcept(edit.tree() == null ? null : edit.tree().concept());
                var tree = new Node(id(model.createNode(type)), feature(type), List.of(), List.of(), List.of());
                yield Edit.add(required(edit.parent(), "Parent node", 400), edit.feature(), edit.before(), tree, null);
            }
            case "add" -> {
                if (edit.tree() == null) throw new IllegalArgumentException("Add requires a subtree.");
                yield Edit.add(edit.parent(), edit.feature(), edit.before(), edit.tree(), edit.parent() == null ? folder(edit.folder()) : null);
            }
            case "folder" -> Edit.folder(edit.node(), folder(edit.folder()));
            case "move" -> new Edit(edit.kind(), edit.node(), edit.parent(), edit.feature(), edit.before(), null, null, null,
                    edit.parent() == null && edit.folder() != null ? folder(edit.folder()) : null);
            case "property", "reference", "remove" -> edit;
            default -> throw new IllegalArgumentException("Unknown edit " + edit.kind());
        };
    }

    void validate(MemoryModel model, Edit edit) {
        SNode node = edit.kind().equals("add") ? null : ModelTree.require(model, edit.node());
        switch (edit.kind()) {
            case "add", "move" -> {
                SNode parent = edit.parent() == null ? null : ModelTree.require(model, edit.parent());
                SConcept concept = node == null ? knownConcept(edit.tree().concept()) : node.getConcept();
                if (parent == null) {
                    if (edit.feature() != null || edit.before() != null) throw new IllegalArgumentException("Roots are placed by folder.");
                    if (!ConstraintsCanBeFacade.checkCanBeRoot(new CanBeRootContext(concept, model)).isEmpty()) {
                        throw new IllegalArgumentException(concept.getName() + " cannot be a root in this model.");
                    }
                } else {
                    SContainmentLink role = findRole(parent.getConcept(), edit.feature());
                    for (var ancestor = parent; ancestor != null; ancestor = ancestor.getParent()) {
                        if (ancestor == node) throw new IllegalArgumentException("A node cannot contain itself.");
                    }
                    if (edit.before() != null) {
                        SNode anchor = ModelTree.require(model, edit.before());
                        if (anchor == node || anchor.getParent() != parent) throw new IllegalArgumentException("Invalid insertion anchor.");
                    }
                    if (!validChild(parent, node, role, concept)) throw new IllegalArgumentException(concept.getName() + " is invalid in " + role.getName() + ".");
                }
                if (edit.tree() != null) validateShape(edit.tree());
            }
            case "property" -> {
                SProperty property = findProperty(node.getConcept(), edit.feature());
                if (node.getParent() == null && PACKAGE.equals(property)) throw new IllegalArgumentException("Use the folder edit for a root.");
                validateValue(node, property, edit.value());
            }
            case "reference" -> {
                SReferenceLink feature = findReference(node.getConcept(), edit.feature());
                if (edit.target() != null) {
                    SNode target = resolve(model, edit.target());
                    // A deleted or unavailable target retains its identity until it is repaired.
                    if (target != null && (!target.getConcept().isSubConceptOf(feature.getTargetConcept())
                            || !scope(node, feature).contains(target))) {
                        throw new IllegalArgumentException("The target is outside the scope of " + feature.getName() + ".");
                    }
                }
            }
            case "folder" -> {
                if (node.getParent() != null) throw new IllegalArgumentException("Only roots can be moved to folders.");
            }
            case "remove" -> { }
            default -> throw new IllegalArgumentException("Unknown edit " + edit.kind());
        }
    }

    private void validateShape(Node tree) {
        var concept = knownConcept(tree.concept());
        var seenProperties = new java.util.HashSet<String>();
        for (var property : tree.properties()) {
            var field = findProperty(concept, property.feature());
            if (!seenProperties.add(property.feature().id())) throw new IllegalArgumentException("Duplicate property " + field.getName());
            validateValue(null, field, property.value());
        }
        var seenReferences = new java.util.HashSet<String>();
        for (var association : tree.references()) {
            var link = findReference(concept, association.feature());
            if (!seenReferences.add(association.feature().id())) throw new IllegalArgumentException("Duplicate reference " + link.getName());
        }
        var singleRoles = new java.util.HashSet<String>();
        for (var child : tree.children()) {
            var link = findRole(concept, child.role());
            if (!knownConcept(child.node().concept()).isSubConceptOf(link.getTargetConcept())
                    || (!link.isMultiple() && !singleRoles.add(child.role().id()))) {
                throw new IllegalArgumentException("Invalid contents for " + link.getName());
            }
            validateShape(child.node());
        }
    }

    Details details(MemoryModel model, String id) {
        SNode node = ModelTree.require(model, id);
        var concept = node.getConcept();
        var properties = concept.getProperties().stream().filter(p -> node.getParent() != null || !PACKAGE.equals(p))
                .sorted(Comparator.comparing(SProperty::getName)).map(p -> new PropertyField(feature(p), node.getProperty(p))).toList();
        var references = concept.getReferenceLinks().stream().sorted(Comparator.comparing(SReferenceLink::getName)).map(link -> {
            var reference = node.getReference(link);
            Target target = target(reference, model);
            SNode resolved = target != null && target.node() == null ? reference.getTargetNode() : resolve(model, target);
            return new ReferenceField(feature(link), target, resolved != null, resolved == null ? null : label(resolved));
        }).toList();
        List<Containment> roles = new ArrayList<>();
        for (var role : concept.getContainmentLinks()) {
            var candidates = runtime.concepts.stream().filter(child -> validChild(node, null, role, child)).map(testbed.shared.NodeCodec::feature).toList();
            if (!candidates.isEmpty()) roles.add(new Containment(feature(role), candidates));
        }
        roles.sort(Comparator.comparing(role -> role.role().name()));
        return new Details(id, label(node), feature(concept), properties, references, roles);
    }

    List<TargetChoice> targets(MemoryModel model, String id, String featureId, String query) {
        SNode node = ModelTree.require(model, id);
        var link = findReference(node.getConcept(), new Feature(featureId, ""));
        var result = new ArrayList<TargetChoice>();
        String search = query.toLowerCase(java.util.Locale.ROOT);
        for (SNode target : scope(node, link).getAvailableElements("")) {
            if (target == null || !target.getConcept().isSubConceptOf(link.getTargetConcept())) continue;
            String label = label(target);
            if (!label.toLowerCase(java.util.Locale.ROOT).contains(search)) continue;
            String modelRef = target.getModel() == model ? null : persistence().asString(target.getModel().getReference());
            result.add(new TargetChoice(new Target(modelRef, id(target), label), label, target.getConcept().getName()));
        }
        return result.stream().distinct().sorted(Comparator.comparing(TargetChoice::label).thenComparing(t -> t.target().node())).limit(250).toList();
    }

    private static Scope scope(SNode node, SReferenceLink link) {
        return ModelConstraints.getReferenceDescriptor(node, link).getScope();
    }

    private boolean validChild(SNode parent, SNode child, SContainmentLink role, SConcept concept) {
        if (!concept.isSubConceptOf(role.getTargetConcept())) return false;
        if (!role.isMultiple()) {
            for (SNode existing : parent.getChildren(role)) if (existing != child) return false;
        }
        var context = new ContainmentContext.Builder().parentNode(parent).childNode(child).childConcept(concept).link(role).build();
        if (!ConstraintsCanBeFacade.checkCanBeParent(context).isEmpty() || !ConstraintsCanBeFacade.checkCanBeChild(context).isEmpty()) return false;
        for (var ancestor = parent; ancestor != null; ancestor = ancestor.getParent()) {
            var ancestorContext = new CanBeAncestorContext.Builder().ancestorNode(ancestor).parentNode(parent)
                    .descendantNode(child).childConcept(concept).link(role).build();
            if (!ConstraintsCanBeFacade.checkCanBeAncestor(ancestorContext).isEmpty()) return false;
        }
        return true;
    }

    private SConcept knownConcept(Feature feature) {
        if (feature == null) throw new IllegalArgumentException("A concept is required.");
        var concept = concept(feature);
        if (!concept.isValid() || concept.isAbstract()
                || runtime.languages.stream().noneMatch(language -> language.equals(concept.getLanguage()))) {
            throw new IllegalArgumentException("Unknown or non-instantiable Agreement or Formula concept " + feature.name());
        }
        return concept;
    }

    private static SContainmentLink findRole(SConcept concept, Feature feature) {
        return concept.getContainmentLinks().stream().filter(role -> hasId(feature, feature(role))).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Containment role is not present on " + concept.getName() + "."));
    }
    private static SProperty findProperty(SConcept concept, Feature field) {
        return concept.getProperties().stream().filter(p -> hasId(field, feature(p))).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Property is not present on " + concept.getName() + "."));
    }
    private static SReferenceLink findReference(SConcept concept, Feature field) {
        return concept.getReferenceLinks().stream().filter(r -> hasId(field, feature(r))).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Reference is not present on " + concept.getName() + "."));
    }
    private static boolean hasId(Feature want, Feature actual) { return want != null && Objects.equals(want.id(), actual.id()); }

    private static void validateValue(SNode node, SProperty property, String value) {
        if (value == null) return;
        if (value.indexOf('\0') >= 0) throw new IllegalArgumentException("A property cannot contain NUL.");
        Object typed = property.getType().fromString(value);
        if (typed == SType.NOT_A_VALUE) throw new IllegalArgumentException("Invalid value for " + property.getName() + ".");
        if (node != null && !ConceptRegistry.getInstance().getConstraintsDescriptor(node.getConcept()).getProperty(property)
                .validateValue(node, typed, ignored -> {})) {
            throw new IllegalArgumentException("The language rejected the value for " + property.getName() + ".");
        }
    }

    static String required(String input, String label, int max) {
        if (input == null || input.isBlank() || input.length() > max || input.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(label + " must contain 1 to " + max + " characters.");
        }
        return input.strip();
    }

    private static String folder(String input) {
        if (input == null || input.isBlank()) return "";
        String path = input.strip();
        if (path.length() > 200 || path.indexOf('.') >= 0 || path.indexOf('\\') >= 0 || path.chars().anyMatch(Character::isISOControl)
                || List.of(path.split("/", -1)).stream().anyMatch(String::isBlank)) {
            throw new IllegalArgumentException("Use nonempty folder names separated by /, without dots or backslashes.");
        }
        return path;
    }
}
