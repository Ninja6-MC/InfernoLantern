package com.ninja6.infernolantern.structure;

import com.ninja6.infernolantern.repository.*;
import com.ninja6.infernolantern.recovery.RecoveryEnvelope;
import com.ninja6.infernolantern.scheduling.WorldScheduler;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import static com.ninja6.infernolantern.repository.RepositoryRecords.*;

/** Journaled structure transitions. World/player saves are independent of database commits. */
public final class StructureLifecycle implements AutoCloseable {
    public enum Action { PLACE, EXPAND, COMPACT, BREAK, ADMIN_RECOVER, DEFEAT, BLAST }
    public enum Outcome { COMMITTED, REJECTED, STORAGE_HELD, ROLLED_BACK, QUARANTINED }
    public record Result(Outcome outcome,UUID operation) {}
    /** Managed variants require the current catalog revision; unmanaged legacy policies keep their own revision. */
    public record Policy(long revision,double expansionPercent,long cooldownMillis,long now,boolean explicitOverride) {
        public Policy {
            if(revision<0||!Double.isFinite(expansionPercent)||expansionPercent<=0||expansionPercent>100||cooldownMillis<0||now<0)throw new IllegalArgumentException("Policy bounds");
        }
    }
    /** Session and revision are capabilities to revalidate, not permanent ownership. */
    public record Request(UUID operation,UUID tower,long rowVersion,long generation,long revision,UUID actor,UUID session,
                          Action action,Position base,Policy policy,BlastImpact impact) {
        public Request(UUID operation,UUID tower,long rowVersion,long generation,long revision,UUID actor,UUID session,
                       Action action,Position base,Policy policy){
            this(operation,tower,rowVersion,generation,revision,actor,session,action,base,policy,null);
        }
        public Request {
            Objects.requireNonNull(operation);Objects.requireNonNull(tower);Objects.requireNonNull(action);
            Objects.requireNonNull(base);Objects.requireNonNull(policy);
            if(action==Action.DEFEAT||action==Action.BLAST){
                if(actor!=null||session!=null||policy.explicitOverride())throw new IllegalArgumentException("System transition has no player authority");
            }else{Objects.requireNonNull(actor);Objects.requireNonNull(session);}
            if((action==Action.BLAST)!=(impact!=null)
                    ||impact!=null&&(!operation.equals(impact.operation(tower))||!base.world().equals(impact.world())))
                throw new IllegalArgumentException("Blast ownership");
            if(rowVersion<0||generation<0||revision<0)throw new IllegalArgumentException("Expected version");
        }
        public WorldScheduler.Anchor anchor(){return new WorldScheduler.Anchor(base.world(),base.x()>>4,base.z()>>4);}
    }
    /** Every clearance voxel must be represented, including unchanged AIR/fluid cells. */
    public record Preparation(List<Component> manifest,Ground stagedGround,Document evidence) {
        public Preparation {manifest=List.copyOf(manifest);Objects.requireNonNull(evidence);}
    }
    public record Claim(Request request,Operation operation,Preparation preparation) {}
    /** All calls run on the owner scheduler. No automatic replay or replacement is permitted. */
    public interface WorldEffects {
        Preparation prepare(Request request,TowerSnapshot before);
        boolean validate(Claim claim);
        default boolean detachedPlacement() { return false; }
        default CommitPermit commitPermit() { return null; }
        boolean apply(Claim claim);
        boolean verify(Claim claim);
        /** Restore only provably owned effects and verify the original source/structure. */
        boolean rollback(Claim claim);
        /** Remove only this unadmitted unavailable stage, never the source or an unrelated entity. */
        void discard(Request request,Preparation preparation);
        /** Ground delivery remains unavailable until the completed row is re-read and verified here. */
        boolean activate(Claim claim,TowerSnapshot completed);
    }
    private final SqliteRepository repository;
    private final WorldScheduler scheduler;
    private final LongSupplier exitClock;
    private final Set<UUID> inFlight=ConcurrentHashMap.newKeySet();
    private volatile boolean closed;
    public StructureLifecycle(SqliteRepository repository,WorldScheduler scheduler){
        this(repository,scheduler,System::currentTimeMillis);
    }
    /** Clock runs on the SQL worker and must have no Paper dependencies. */
    public StructureLifecycle(SqliteRepository repository,WorldScheduler scheduler,LongSupplier exitClock){
        this.repository=Objects.requireNonNull(repository);this.scheduler=Objects.requireNonNull(scheduler);this.exitClock=Objects.requireNonNull(exitClock);
    }
    public CompletableFuture<Result> execute(Request request,WorldEffects effects){
        Objects.requireNonNull(request);Objects.requireNonNull(effects);
        if(request.action()==Action.DEFEAT||request.action()==Action.BLAST)return done(Outcome.REJECTED,request.operation());
        return executeOwned(request,effects,before->true);
    }
    /** Entry point for an already settled zero-HP deployment. No player/session or override is fabricated. */
    public CompletableFuture<Result> defeat(UUID operation,TowerSnapshot zero,Policy policy,WorldEffects effects,BooleanSupplier policyCurrent){
        Objects.requireNonNull(effects);Objects.requireNonNull(policyCurrent);
        Tower tower=zero.state().tower();
        if(!zero.mutationReady()||tower.form()!=Form.EXPANDED||tower.hp()!=0)return done(Outcome.REJECTED,operation);
        return executeOwned(new Request(operation,tower.id(),zero.rowVersion(),tower.generation(),tower.deploymentRevision(),
                null,null,Action.DEFEAT,tower.position(),policy),effects,before->policyCurrent.getAsBoolean());
    }
    /** Only a complete owner-authorized hit may enter the physical blast path. */
    public CompletableFuture<Result> blast(TowerSnapshot before,Policy policy,BlastImpact impact,WorldEffects effects,
                                           BlastImpact.Authority authority){
        Objects.requireNonNull(effects);Objects.requireNonNull(authority);
        Tower tower=before.state().tower();UUID operation=impact.operation(tower.id());
        if(!before.mutationReady()||!impact.matches(before.state()))return done(Outcome.REJECTED,operation);
        var request=new Request(operation,tower.id(),before.rowVersion(),tower.generation(),tower.deploymentRevision(),
                null,null,Action.BLAST,tower.position(),policy,impact);
        return executeOwned(request,effects,new CurrentAccess(){
            private CommitPermit permit;
            @Override public boolean allowed(State actual){
                if(!before.state().equals(actual))return false;
                BlastImpact.Observation observation=authority.inspect(impact,actual);
                permit=impact.permits(observation)?observation.permit():null;
                if(permit==null)return false;
                try{permit.requireValid();return true;}
                catch(RepositoryException.CommitRevoked revoked){return false;}
            }
            @Override public CommitPermit commitPermit(){return permit;}
        });
    }
    @FunctionalInterface private interface CurrentAccess {
        boolean allowed(State before);
        default CommitPermit commitPermit(){return null;}
    }
    private CompletableFuture<Result> executeOwned(Request request,WorldEffects effects,CurrentAccess policyCurrent){
        if(closed||!inFlight.add(request.operation()))return done(Outcome.REJECTED,request.operation());
        return repository.operation(request.operation()).thenCompose(receipt->{
            if(receipt.isPresent()){
                if(!sameReceipt(request,receipt.get())||receipt.get().phase()!=Phase.COMPLETE)return done(Outcome.QUARANTINED,request.operation());
                return repository.tower(request.tower()).thenCompose(row->done(row.isPresent()&&row.get().mutationReady()?Outcome.COMMITTED:Outcome.QUARANTINED,request.operation()));
            }
            return repository.tower(request.tower()).thenCompose(found->{
                if(closed||found.isEmpty()||!matches(request,found.get()))return done(Outcome.REJECTED,request.operation());
                TowerSnapshot before=found.get();
                return scheduler.supply(request.anchor(),()->closed||!policyCurrent.allowed(before.state())?null:effects.prepare(request,before)).thenCompose(prepared->{
                    if(prepared==null)return done(Outcome.REJECTED,request.operation());
                    Intent intent;
                    try { State after=after(request,before.state(),prepared);
                        var context=RecoveryEnvelope.decode(prepared.evidence()).filter(c->c.kind().equals(kind(request))&&c.anchor().equals(request.anchor()));
                        Document original=RecoveryEnvelope.original(prepared.evidence());
                        Document payload=new Document(1,fingerprint(request)+"\n"
                                +(request.impact()==null?"":request.impact().encode()+"\n")+original.content());
                        Document recovery=recoveryEvidence(request,payload,context);
                        intent=new Intent(request.operation(),request.tower(),before.rowVersion(),request.generation(),request.revision(),kind(request),after,recovery);
                    } catch(RuntimeException invalid){return discard(request,effects,prepared,Outcome.REJECTED);}
                    boolean detached=request.action()==Action.PLACE&&effects.detachedPlacement();
                    var admission=detached?repository.beginDetachedPlacementIntent(intent,request.policy().revision())
                            :repository.beginStructureIntent(intent,request.policy().revision());
                    return admission.handle((operation,failure)->{
                        if(failure==null){
                            var armed=detached?repository.armDetachedPlacement(operation):CompletableFuture.completedFuture(operation);
                            return armed.handle((ready,unavailable)->unavailable==null
                                    ?run(new Claim(request,ready,prepared),effects,policyCurrent)
                                    :discard(request,effects,prepared,Outcome.QUARANTINED)).thenCompose(result->result);
                        }
                        // A known CAS conflict rolled back admission. An unknown I/O outcome may have persisted.
                        Throwable cause=unwrap(failure);
                        if (cause instanceof RepositoryException.Conflict && cause.getSuppressed().length == 0) {
                            Outcome outcome = cause instanceof RepositoryException.NativeCapacity
                                    ? Outcome.STORAGE_HELD : Outcome.REJECTED;
                            return discard(request,effects,prepared,outcome);
                        }
                        return done(Outcome.QUARANTINED,request.operation());
                    }).thenCompose(f->f);
                });
            });
        }).exceptionally(failure->new Result(Outcome.QUARANTINED,request.operation()))
                .whenComplete((result,failure)->inFlight.remove(request.operation()));
    }
    private static Document recoveryEvidence(Request request,Document payload,Optional<RecoveryEnvelope.Context> prepared){
        String kind=kind(request);
        if(timedStructureExit(kind)){
            long duration=request.policy().cooldownMillis();
            boolean matches=prepared.filter(context->context.profile()==RecoveryEnvelope.Profile.STRUCTURE
                    &&Objects.equals(context.exitCooldownMillis(),duration)).isPresent();
            return matches?RecoveryEnvelope.timedStructure(kind,request.anchor(),payload,duration)
                    :RecoveryEnvelope.timedAdministrative(kind,request.anchor(),payload,duration);
        }
        return prepared.isPresent()?RecoveryEnvelope.structure(kind,request.anchor(),payload,prepared.get().inventory())
                :RecoveryEnvelope.administrative(kind,request.anchor(),payload);
    }
    private CompletableFuture<Boolean> variantReady(Request r,String variant){
        return repository.variant(variant).thenApply(found->found.isPresent()&&((r.action()!=Action.PLACE&&r.action()!=Action.EXPAND)||found.get().status()==VariantStatus.ACTIVE));
    }
    private CompletableFuture<Result> discard(Request r,WorldEffects effects,Preparation prepared,Outcome outcome){
        return scheduler.supply(r.anchor(),()->{effects.discard(r,prepared);return new Result(outcome,r.operation());})
                .exceptionally(failure->new Result(Outcome.QUARANTINED,r.operation()));
    }
    private CompletableFuture<Result> run(Claim claim,WorldEffects effects,CurrentAccess policyCurrent){
        Request r=claim.request();
        return variantReady(r,claim.operation().before().tower().variantId()).thenCompose(variantReady->scheduler.supply(r.anchor(),()->!closed&&variantReady&&policyCurrent.allowed(claim.operation().before())&&effects.validate(claim)&&effects.apply(claim)))
                .handle((applied,failure)->failure==null&&Boolean.TRUE.equals(applied)).thenCompose(applied->{
                    if(!applied)return rollback(claim,effects);
                    return variantReady(r,claim.operation().before().tower().variantId()).thenCompose(variantReady->scheduler.supply(r.anchor(),()->!closed&&variantReady&&policyCurrent.allowed(claim.operation().before())&&effects.validate(claim)&&effects.verify(claim)))
                            .handle((verified,failure)->failure==null&&Boolean.TRUE.equals(verified))
                            .thenCompose(verified->verified?finish(claim,effects,policyCurrent):rollback(claim,effects));
                });
    }
    private record CommitCheck(CommitPermit permit) {}
    private CompletableFuture<Result> finish(Claim claim,WorldEffects effects,CurrentAccess policyCurrent){
        Operation op=claim.operation();UUID id=op.intent().id();
        return repository.advanceOperation(id,op.rowVersion(),Phase.INTENT,Phase.EFFECTS_APPLIED,"Owner verified named structure effects; world/player saves remain independent")
                .thenCompose(applied->variantReady(claim.request(),op.before().tower().variantId())
                        .thenCompose(ready->scheduler.supply(claim.request().anchor(),()->!closed&&ready&&policyCurrent.allowed(claim.operation().before())&&effects.validate(claim)
                                ?new CommitCheck(combine(policyCurrent.commitPermit(),effects.commitPermit())):null))
                        .handle((check,failure)->failure==null?check:null)
                        .thenCompose(check->check==null?rollback(claim,effects,applied):complete(claim,effects,applied,check.permit())))
                .exceptionallyCompose(failure->quarantineLatest(claim));
    }
    private static CommitPermit combine(CommitPermit first,CommitPermit second){
        if(first==null)return second;
        if(second==null)return first;
        return CommitPermit.allOf(first,second);
    }
    private CompletableFuture<Result> complete(Claim claim,WorldEffects effects,Operation applied,CommitPermit permit){
        UUID id=applied.intent().id();
        CompletableFuture<Operation> completion;
        String evidence="Verified structure effects, not an atomic Minecraft save";
        Policy policy=claim.request().policy();
        if(timedStructureExit(applied.intent().kind())){
            completion=repository.completeStructureExit(id,applied.rowVersion(),policy.revision(),evidence,permit,exitClock);
        }else{
            completion=repository.completeStructureOperation(id,applied.rowVersion(),policy.revision(),evidence,permit);
        }
        return completion
                .<CompletableFuture<Result>>handle((committed,failure)->{
                    if(failure!=null){
                        Throwable cause=unwrap(failure);
                        return (cause instanceof RepositoryException.CatalogSuperseded||cause instanceof RepositoryException.CommitRevoked)
                                &&cause.getSuppressed().length==0
                                ?rollback(claim,effects,applied):quarantineLatest(claim);
                    }
                    Claim completed=timedStructureExit(committed.intent().kind())?new Claim(claim.request(),committed,claim.preparation()):claim;
                    return repository.tower(applied.intent().towerId())
                            .thenCompose(found->scheduler.supply(claim.request().anchor(),()->!closed&&found.isPresent()&&effects.activate(completed,found.get())))
                            .handle((active,error)->error==null&&Boolean.TRUE.equals(active))
                            .thenCompose(active->active?done(Outcome.COMMITTED,id):freezeCompleted(completed));
                }).thenCompose(result->result);
    }
    private CompletableFuture<Result> rollback(Claim claim,WorldEffects effects){
        return rollback(claim,effects,claim.operation());
    }
    private CompletableFuture<Result> rollback(Claim claim,WorldEffects effects,Operation pending){
        return markQuarantined(pending).thenCompose(quarantined->
                scheduler.supply(claim.request().anchor(),()->!closed&&effects.rollback(claim))
                        .handle((restored,failure)->failure==null&&Boolean.TRUE.equals(restored))
                        .thenCompose(restored->{
                            if(!restored)return done(Outcome.QUARANTINED,claim.request().operation());
                            return repository.resolveRollback(quarantined.intent().id(),quarantined.rowVersion(),"Owner proved source and original structure restored; only owned effects compensated")
                                    .thenCompose(done->done(Outcome.ROLLED_BACK,claim.request().operation()));
                        })).exceptionallyCompose(failure->quarantineLatest(claim));
    }
    private CompletableFuture<Operation> markQuarantined(Operation op){
        if(op.phase()==Phase.RECONCILING)return CompletableFuture.completedFuture(op);
        return repository.advanceOperation(op.intent().id(),op.rowVersion(),op.phase(),Phase.RECONCILING,"Structure source/policy/component outcome uncertain; no replacement or automatic replay");
    }
    private CompletableFuture<Result> quarantineLatest(Claim claim){
        return repository.operation(claim.request().operation()).thenCompose(found->{
            if(found.isEmpty())return done(Outcome.QUARANTINED,claim.request().operation());
            if(found.get().phase()==Phase.COMPLETE)return freezeCompleted(new Claim(claim.request(),found.get(),claim.preparation()));
            if(!found.get().pending())return done(Outcome.QUARANTINED,claim.request().operation());
            return markQuarantined(found.get()).thenCompose(op->done(Outcome.QUARANTINED,op.intent().id()));
        }).exceptionally(failure->new Result(Outcome.QUARANTINED,claim.request().operation()));
    }
    private CompletableFuture<Result> freezeCompleted(Claim claim){
        // Completion is not evidence that a staged drop became usable; freeze the latest exact receipt.
        return repository.tower(claim.request().tower()).thenCompose(found->{
            if(found.isEmpty())return done(Outcome.QUARANTINED,claim.request().operation());
            TowerSnapshot row=found.get();
            if(row.activeOperation()!=null||row.rowVersion()!=Math.addExact(claim.request().rowVersion(),2)||!row.state().equals(claim.operation().intent().after()))return done(Outcome.QUARANTINED,claim.request().operation());
            var intent=new Intent(UUID.randomUUID(),row.state().tower().id(),row.rowVersion(),row.state().tower().generation(),row.state().tower().deploymentRevision(),"structure-activation-review",row.state(),new Document(1,"Completed operation activation uncertain; preserve exact staged delivery and save evidence"));
            return repository.beginNewIntent(intent).thenCompose(this::markQuarantined).thenCompose(op->done(Outcome.QUARANTINED,claim.request().operation()));
        }).exceptionally(failure->new Result(Outcome.QUARANTINED,claim.request().operation()));
    }
    private static boolean matches(Request r,TowerSnapshot row){
        Tower t=row.state().tower();
        if(!row.mutationReady()||row.rowVersion()!=r.rowVersion()||t.generation()!=r.generation()||t.deploymentRevision()!=r.revision())return false;
        if(r.action()!=Action.PLACE&&!r.base().equals(t.position()))return false;
        return switch(r.action()){
            case PLACE->t.form()==Form.PORTABLE;
            case EXPAND->t.form()==Form.COMPACT&&hasExpansionHealth(t,r.policy().expansionPercent())
                    &&(r.policy().explicitOverride()||r.policy().now()>=t.expandAfter());
            case COMPACT->t.form()==Form.EXPANDED&&(r.policy().explicitOverride()||r.actor().equals(t.controller()));
            case DEFEAT->t.form()==Form.EXPANDED&&t.hp()==0;
            case BLAST->r.impact().matches(row.state());
            case BREAK->t.form()==Form.COMPACT;
            case ADMIN_RECOVER->t.form()==Form.EXPANDED&&r.policy().explicitOverride();
        };
    }
    public static boolean hasExpansionHealth(Tower tower,double percent){
        return expansionHealthShortfall(tower,percent).signum()==0;
    }
    /** Same decimal threshold for the displayed shortfall and the expansion gate. */
    public static BigDecimal expansionHealthShortfall(Tower tower,double percent){
        if(!Double.isFinite(percent)||percent<=0||percent>100)throw new IllegalArgumentException("Expansion health percent");
        return BigDecimal.valueOf(tower.maximumHp()).multiply(BigDecimal.valueOf(percent)).movePointLeft(2)
                .subtract(BigDecimal.valueOf(tower.hp())).max(BigDecimal.ZERO);
    }
    private static State after(Request r,State before,Preparation prepared){
        Tower t=before.tower();Form form=switch(r.action()){case PLACE,COMPACT,DEFEAT->Form.COMPACT;case EXPAND->Form.EXPANDED;case BREAK,ADMIN_RECOVER,BLAST->Form.GROUND;};
        long generation=r.action()==Action.PLACE||form==Form.GROUND?Math.incrementExact(t.generation()):t.generation();
        long revision=Math.incrementExact(t.deploymentRevision());
        double hp=r.impact()==null?t.hp():r.impact().remainingHp(t.hp());
        long repairAfter=r.impact()==null?t.repairAfter():r.impact().repairAfter(t);
        Tower next=new Tower(t.id(),t.variantId(),hp,t.maximumHp(),form,generation,revision,form==Form.EXPANDED?r.actor():null,
                form==Form.GROUND?null:r.base(),t.light(),t.defence(),t.expandAfter(),repairAfter);
        if(form==Form.GROUND){Ground g=Objects.requireNonNull(prepared.stagedGround());
            if(!g.deliveryOperation().equals(r.operation())||!g.world().equals(r.base().world())||g.chunkX()!=r.anchor().chunkX()||g.chunkZ()!=r.anchor().chunkZ()||!prepared.manifest().isEmpty())throw new IllegalArgumentException("Ground staging ownership");
        }else if(prepared.stagedGround()!=null)throw new IllegalArgumentException("Unexpected drop");
        Set<Cell> unique=new HashSet<>();boolean base=false;
        for(Component c:prepared.manifest()){
            if(!c.world().equals(r.base().world())||(c.x()>>4)!=r.anchor().chunkX()||(c.z()>>4)!=r.anchor().chunkZ())throw new IllegalArgumentException("Unsupported cross-chunk geometry");
            if(c.kind()==ComponentKind.BLOCK&&!unique.add(new Cell(c.world(),c.x(),c.y(),c.z())))throw new IllegalArgumentException("Duplicate clearance voxel");
            if(c.kind()==ComponentKind.BLOCK&&c.x()==r.base().x()&&c.y()==r.base().y()&&c.z()==r.base().z())base=true;
        }
        if(form!=Form.GROUND&&!base)throw new IllegalArgumentException("Base clearance missing");
        for(Component c:prepared.manifest())if(c.kind()==ComponentKind.ENTITY&&!unique.contains(new Cell(c.world(),c.x(),c.y(),c.z())))throw new IllegalArgumentException("Entity outside declared clearance");
        if(!unique.isEmpty()){
            long minX=unique.stream().mapToInt(Cell::x).min().orElseThrow(),maxX=unique.stream().mapToInt(Cell::x).max().orElseThrow();
            long minY=unique.stream().mapToInt(Cell::y).min().orElseThrow(),maxY=unique.stream().mapToInt(Cell::y).max().orElseThrow();
            long minZ=unique.stream().mapToInt(Cell::z).min().orElseThrow(),maxZ=unique.stream().mapToInt(Cell::z).max().orElseThrow();
            long dx=maxX-minX+1,dy=maxY-minY+1,dz=maxZ-minZ+1;
            if(dx>MAX_COMPONENTS||dy>MAX_COMPONENTS||dz>MAX_COMPONENTS||dx*dy*dz!=unique.size())throw new IllegalArgumentException("Incomplete declared clearance box");
        }
        if(form==Form.COMPACT&&unique.size()!=1)throw new IllegalArgumentException("Compact footprint must be one voxel");
        return new State(next,prepared.stagedGround(),prepared.manifest());
    }
    private static String fingerprint(Request r){
        // Keep existing receipts stable after adding blast-specific request evidence.
        return r.impact()==null?"Request[operation="+r.operation()+", tower="+r.tower()+", rowVersion="+r.rowVersion()
                +", generation="+r.generation()+", revision="+r.revision()+", actor="+r.actor()+", session="+r.session()
                +", action="+r.action()+", base="+r.base()+", policy="+r.policy()+"]"
                :"blast-request:"+r.operation()+":"+r.tower()+":"+r.rowVersion()+":"+r.generation()+":"+r.revision()
                +":"+r.policy().revision()+":"+r.policy().cooldownMillis();
    }
    static String kind(Request r){
        return switch(r.action()){
            case COMPACT->STRUCTURE_EXIT_COMPACT;
            case ADMIN_RECOVER->STRUCTURE_EXIT_RECOVER;
            case DEFEAT->STRUCTURE_DEFEAT;
            case BLAST->r.impact().expanded()?STRUCTURE_EXIT_BLAST:STRUCTURE_BLAST;
            default->"structure-"+r.action().name().toLowerCase(Locale.ROOT);
        };
    }
    private static boolean sameReceipt(Request r,Operation op){
        String storedKind=op.intent().kind();
        boolean matchingKind=storedKind.equals(kind(r))
                ||r.action()==Action.COMPACT&&storedKind.equals("structure-compact")
                ||r.action()==Action.ADMIN_RECOVER&&storedKind.equals("structure-admin_recover");
        return matchingKind&&RecoveryEnvelope.original(op.intent().effects()).content().startsWith(fingerprint(r)+"\n"+(r.impact()==null?"":r.impact().encode()+"\n"))&&op.intent().towerId().equals(r.tower())&&op.intent().expectedRowVersion()==r.rowVersion()
                &&op.intent().expectedGeneration()==r.generation()&&op.intent().expectedDeploymentRevision()==r.revision();
    }
    private static Throwable unwrap(Throwable e){while(e instanceof CompletionException&&e.getCause()!=null)e=e.getCause();return e;}
    private static CompletableFuture<Result> done(Outcome outcome,UUID id){return CompletableFuture.completedFuture(new Result(outcome,id));}
    @Override public void close(){closed=true;}
}
