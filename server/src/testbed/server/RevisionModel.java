package testbed.server;

import jetbrains.mps.project.ModuleId;
import jetbrains.mps.project.Solution;
import jetbrains.mps.project.structure.modules.SolutionDescriptor;
import org.jetbrains.mps.openapi.model.SModel;
import org.jetbrains.mps.openapi.model.SModelId;
import org.jetbrains.mps.openapi.model.SModelReference;
import org.jetbrains.mps.openapi.module.ModelAccess;
import org.jetbrains.mps.openapi.module.RepositoryAccess;
import org.jetbrains.mps.openapi.module.SModule;
import org.jetbrains.mps.openapi.module.SModuleId;
import org.jetbrains.mps.openapi.module.SRepository;
import org.jetbrains.mps.openapi.module.SRepositoryListener;
import testbed.shared.MemoryModel;
import testbed.shared.ModelTree;

import java.util.List;

import static testbed.shared.Wire.Repository;
import static testbed.shared.Wire.Root;

/** A revision resolves its own model identity before consulting the loaded MPS libraries. */
final class RevisionModel implements SRepository {
    private final SRepository libraries;
    private final Solution module;
    final MemoryModel model;

    RevisionModel(SRepository libraries, SModelReference reference) {
        this.libraries = libraries;
        var descriptor = new SolutionDescriptor();
        descriptor.setId((ModuleId) reference.getModuleReference().getModuleId());
        descriptor.setNamespace(reference.getModuleReference().getModuleName());
        module = new Solution(descriptor, null);
        // Attach only the model. The MPS library repository never registers a per-revision module.
        model = new MemoryModel(reference);
        model.attach(this);
        module.registerModel(model);
    }

    static RevisionModel restore(AgreementRuntime runtime, Repository repository, List<Root> roots) {
        var revision = runtime.revision(repository);
        try {
            for (Root root : roots) ModelTree.load(revision.model, root);
            return revision;
        } catch (RuntimeException | Error failure) {
            revision.close();
            throw failure;
        }
    }

    void close() { module.unregisterModel(model); }
    @Override public SModule getModule(SModuleId id) {
        return module.getModuleId().equals(id) ? module : libraries.getModule(id);
    }
    @Override public SModel getModel(SModelId id) { return model.getModelId().equals(id) ? model : libraries.getModel(id); }
    @Override public Iterable<SModule> getModules() { return libraries.getModules(); }
    @Override public ModelAccess getModelAccess() { return libraries.getModelAccess(); }
    @Override public SRepository getParent() { return libraries; }
    @Override public RepositoryAccess getRepositoryAccess() { return libraries.getRepositoryAccess(); }
    @Override public void saveAll() {}
    @Override public void addRepositoryListener(SRepositoryListener listener) { libraries.addRepositoryListener(listener); }
    @Override public void removeRepositoryListener(SRepositoryListener listener) { libraries.removeRepositoryListener(listener); }
}
