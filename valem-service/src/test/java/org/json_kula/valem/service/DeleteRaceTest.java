package org.json_kula.valem.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.json_kula.valem.core.blob.InMemoryBlobStore;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.core.state.Snapshot;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Delete vs create / mutate races: no wiped new model, no write after a delete, no half delete. */
class DeleteRaceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static ModelSpec spec(String id) {
        try {
            return MAPPER.readValue("{\"id\":\"" + id + "\",\"version\":\"1.0.0\",\"schema\":{}}", ModelSpec.class);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** Persisted spec + audit stand-ins, keyed by model id. */
    private final Map<String, String> persistedSpecs = new ConcurrentHashMap<>();
    private final Map<String, String> audits = new ConcurrentHashMap<>();

    private static void sleepMs(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private ModelService service() {
        ModelService s = new ModelService(new ModelRegistry(), new InMemoryBlobStore());
        s.setSpecPersister(new ModelService.SpecPersister() {
            @Override public void persist(String id, ModelSpec sp, Snapshot b) { persistedSpecs.put(id, "spec"); }
            @Override public void delete(String id) {
                sleepMs(1);   // widen the window between removal and the persisted delete
                persistedSpecs.remove(id);
            }
        });
        s.setAuditSink((m, v, src, mu, r, at) -> audits.put(m, "audit"));
        s.addDeleteListener(new ModelService.DeleteListener() {
            @Override public void onDeleted(String id) {
                sleepMs(1);
                audits.remove(id);
            }
        });
        return s;
    }

    @Test
    void concurrent_delete_and_same_id_create_never_wipe_the_new_model() throws Exception {
        ModelService s = service();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 200; round++) {
                persistedSpecs.clear();
                audits.clear();
                s.createModel(spec("race"));
                CountDownLatch go = new CountDownLatch(1);
                Callable<Object> del = () -> { go.await(); s.deleteModel("race"); return null; };
                Callable<Object> create = () -> {
                    go.await();
                    while (true) {            // the same id is taken until the delete has finished
                        try { s.createModel(spec("race")); break; }
                        catch (ModelAlreadyExistsException retry) { Thread.yield(); }
                    }
                    s.mutate("race", Map.of("$.x", NF.numberNode(1)));   // writes the new model's audit
                    return null;
                };
                Future<Object> deleter = pool.submit(del);
                Future<Object> creator = pool.submit(create);
                go.countDown();
                deleter.get(10, TimeUnit.SECONDS);
                creator.get(10, TimeUnit.SECONDS);

                assertThat(s.listModels()).as("round %s", round).contains("race");
                assertThat(persistedSpecs).as("new model's persisted spec, round %s", round).containsKey("race");
                assertThat(audits).as("new model's audit, round %s", round).containsKey("race");
                s.deleteModel("race");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void a_write_waiting_behind_a_delete_is_rejected_and_persists_nothing() throws Exception {
        ModelService s = new ModelService(new ModelRegistry(), new InMemoryBlobStore());
        s.createModel(spec("m"));
        List<String> events = new CopyOnWriteArrayList<>();
        CountDownLatch inLock = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        s.setMutationPersister((id, mu, at) -> events.add("persist"));
        s.setSpecPersister(new ModelService.SpecPersister() {
            @Override public void persist(String id, ModelSpec sp, Snapshot b) {}
            @Override public void delete(String id) {
                events.add("delete");
                inLock.countDown();   // the delete now holds the model lock (authorized, not yet removed)
                try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        });
        s.setAuditSink((m, v, src, mu, r, at) -> events.add("audit"));

        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<?> deleter = pool.submit(() -> s.deleteModel("m"));
            assertThat(inLock.await(5, TimeUnit.SECONDS)).isTrue();
            Thread[] lateThread = new Thread[1];
            Future<Object> late = pool.submit(() -> {
                lateThread[0] = Thread.currentThread();
                return s.mutate("m", Map.of("$.b", NF.numberNode(2)));
            });
            awaitBlocked(lateThread);   // the write is queued on the model lock behind the delete
            release.countDown();
            deleter.get(5, TimeUnit.SECONDS);
            assertThatThrownBy(() -> late.get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ModelNotFoundException.class);
            int deleteAt = events.indexOf("delete");
            assertThat(deleteAt).isGreaterThanOrEqualTo(0);
            assertThat(events.subList(deleteAt, events.size())).containsExactly("delete");   // nothing after
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private static void awaitBlocked(Thread[] holder) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < end) {
            Thread t = holder[0];
            if (t != null && (t.getState() == Thread.State.BLOCKED || t.getState() == Thread.State.WAITING)) return;
            Thread.sleep(5);
        }
        throw new AssertionError("thread never blocked on the model lock");
    }

    @Test
    void a_failed_persister_delete_keeps_the_model_and_can_be_retried() {
        ModelService s = new ModelService(new ModelRegistry(), new InMemoryBlobStore());
        s.createModel(spec("m"));
        boolean[] fail = {true};
        List<String> fired = new CopyOnWriteArrayList<>();
        s.setSpecPersister(new ModelService.SpecPersister() {
            @Override public void persist(String id, ModelSpec sp, Snapshot b) {}
            @Override public void delete(String id) { if (fail[0]) throw new IllegalStateException("disk full"); }
        });
        s.addDeleteListener(fired::add);

        assertThatThrownBy(() -> s.deleteModel("m")).isInstanceOf(ModelDeleteFailedException.class)
                .hasMessageContaining("'m'").hasCauseInstanceOf(IllegalStateException.class);
        assertThat(s.listModels()).contains("m");
        assertThat(fired).isEmpty();
        s.mutate("m", Map.of("$.a", NF.numberNode(1)));   // still fully usable

        fail[0] = false;
        s.deleteModel("m");
        assertThat(s.listModels()).doesNotContain("m");
        assertThat(fired).containsExactly("m");
    }
}
