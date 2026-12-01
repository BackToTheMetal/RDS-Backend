package testbed.shared;

import jetbrains.mps.smodel.DynamicReference;
import jetbrains.mps.smodel.StaticReference;
import jetbrains.mps.smodel.SNodeUtil;
import jetbrains.mps.smodel.adapter.ids.MetaIdHelper;
import jetbrains.mps.smodel.adapter.ids.SConceptId;
import jetbrains.mps.smodel.adapter.ids.SContainmentLinkId;
import jetbrains.mps.smodel.adapter.ids.SPropertyId;
import jetbrains.mps.smodel.adapter.ids.SReferenceLinkId;
import jetbrains.mps.smodel.adapter.structure.MetaAdapterFactory;
import org.jetbrains.mps.openapi.language.SAbstractConcept;
import org.jetbrains.mps.openapi.language.SConcept;
import org.jetbrains.mps.openapi.language.SContainmentLink;
import org.jetbrains.mps.openapi.language.SProperty;
import org.jetbrains.mps.openapi.language.SReferenceLink;
import org.jetbrains.mps.openapi.model.ResolveInfo;
import org.jetbrains.mps.openapi.model.SModel;
import org.jetbrains.mps.openapi.model.SNode;
import org.jetbrains.mps.openapi.model.SNodeId;
import org.jetbrains.mps.openapi.model.SReference;
import org.jetbrains.mps.openapi.persistence.PersistenceFacade;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static testbed.shared.Wire.*;

public final class NodeCodec {
    public static final SProperty NAME = SNodeUtil.property_INamedConcept_name;
    public static final SProperty PACKAGE = SNodeUtil.property_BaseConcept_virtualPackage;

    private NodeCodec() {}

    public static PersistenceFacade persistence() { return PersistenceFacade.getInstance(); }
    public static String id(SNode node) { return persistence().asString(node.getNodeId()); }
    public static SNodeId parseId(String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("Node ID is required.");
        SNodeId parsed = persistence().createNodeId(id);
        if (parsed == null) throw new IllegalArgumentException("Invalid node ID " + id);
        return parsed;
    }

    public static String label(SNode node) {
        String name = node.getConcept().isSubConceptOf(SNodeUtil.concept_INamedConcept) ? node.getProperty(NAME) : null;
        return name == null || name.isBlank() ? node.getConcept().getName() : name;
    }

    public static Feature feature(SAbstractConcept concept) {
        return new Feature(MetaIdHelper.getConcept(concept).serialize(), concept.getQualifiedName());
    }
    public static Feature feature(SProperty property) {
        return new Feature(MetaIdHelper.getProperty(property).serialize(), property.getName());
    }
    public static Feature feature(SReferenceLink link) {
        return new Feature(MetaIdHelper.getAssociation(link).serialize(), link.getName());
    }
    public static Feature feature(SContainmentLink role) {
        return new Feature(MetaIdHelper.getAggregation(role).serialize(), role.getName());
    }
    public static SConcept concept(Feature feature) {
        return MetaAdapterFactory.getConcept(SConceptId.deserialize(feature.id()), feature.name());
    }
    public static SProperty property(Feature feature) {
        return MetaAdapterFactory.getProperty(SPropertyId.deserialize(feature.id()), feature.name());
    }
    public static SReferenceLink reference(Feature feature) {
        return MetaAdapterFactory.getReferenceLink(SReferenceLinkId.deserialize(feature.id()), feature.name());
    }
    public static SContainmentLink role(Feature feature) {
        return MetaAdapterFactory.getContainmentLink(SContainmentLinkId.deserialize(feature.id()), feature.name());
    }

    public static Node encode(SNode node) {
        List<Property> properties = new ArrayList<>();
        for (var property : node.getProperties()) {
            // The synchronized folder is stored separately from the root contents.
            if (node.getParent() == null && PACKAGE.equals(property)) continue;
            properties.add(new Property(feature(property), node.getProperty(property)));
        }
        properties.sort(Comparator.comparing(p -> p.feature().id()));
        List<Association> references = new ArrayList<>();
        for (var reference : node.getReferences()) {
            references.add(new Association(feature(reference.getLink()), target(reference, node.getModel())));
        }
        references.sort(Comparator.comparing(r -> r.feature().id()));
        List<Child> children = new ArrayList<>();
        for (var child : node.getChildren()) children.add(new Child(feature(child.getContainmentLink()), encode(child)));
        return new Node(id(node), feature(node.getConcept()), properties, references, children);
    }

    public static Target target(SReference reference, SModel model) {
        if (reference == null) return null;
        String hint = switch (reference) {
            case StaticReference staticRef -> staticRef.getResolveInfo();
            case DynamicReference dynamicRef -> dynamicRef.getResolveInfo();
            default -> null;
        };
        var targetModel = reference.getTargetSModelReference();
        return new Target(targetModel == null || targetModel.equals(model.getReference()) ? null : persistence().asString(targetModel),
                reference.getTargetNodeId() == null ? null : persistence().asString(reference.getTargetNodeId()), hint);
    }

    public static SNode resolve(SModel model, Target target) {
        if (target == null || target.node() == null) return null;
        SModel targetModel = target.model() == null ? model : persistence().createModelReference(target.model()).resolve(model.getRepository());
        return targetModel == null ? null : targetModel.getNode(parseId(target.node()));
    }

    public static void setTarget(SNode source, SReferenceLink link, Target target) {
        if (target == null) {
            source.setReferenceTarget(link, null);
        } else if (target.node() == null) {
            // MPS exposes name-based references through a separate resolve-info shape.
            source.setReference(link, ResolveInfo.of(target.hint()));
        } else if (target.model() == null) {
            source.setReference(link, ResolveInfo.of(parseId(target.node()), target.hint()));
        } else {
            var pointer = new jetbrains.mps.smodel.SNodePointer(persistence().createModelReference(target.model()), parseId(target.node()));
            source.setReference(link, ResolveInfo.of(pointer, target.hint()));
        }
    }

    public static SNode instantiate(SModel model, Node data) {
        return instantiate(model, data, new HashSet<>());
    }

    private static SNode instantiate(SModel model, Node data, Set<SNodeId> ids) {
        SNodeId id = parseId(data.id());
        if (!ids.add(id) || model.getNode(id) != null) throw new IllegalArgumentException("Duplicate node ID " + data.id());
        SNode node = model.createNode(concept(data.concept()), id);
        for (var property : data.properties()) node.setProperty(property(property.feature()), property.value());
        for (var reference : data.references()) setTarget(node, reference(reference.feature()), reference.target());
        for (var child : data.children()) node.addChild(role(child.role()), instantiate(model, child.node(), ids));
        return node;
    }
}
