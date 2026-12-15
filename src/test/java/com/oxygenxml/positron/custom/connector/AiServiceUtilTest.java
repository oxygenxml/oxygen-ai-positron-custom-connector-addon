package com.oxygenxml.positron.custom.connector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import okhttp3.Request;
import okhttp3.ResponseBody;
import okio.Timeout;
import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;

/**
 * Tests the thread that delivers the chunks of {@link AiServiceUtil#streamFlow(Call, Class)}.
 *
 * @author cosmin_duna
 */
public class AiServiceUtilTest {

  /**
   * How long the delivery thread waits for more chunks in the tests, in milliseconds.
   */
  private static final long KEEP_ALIVE_MILLIS = 50;

  /**
   * <p><b>Description:</b> The streamed chunks reach the subscriber in order, then the completion, and
   * the daemon thread that delivered them ends afterwards.</p>
   * <p><b>Bug ID:</b> OPA-7721</p>
   *
   * @author cosmin_duna
   *
   * @throws Exception
   */
  @Test
  public void testChunksDeliveredAndThreadEnds() throws Exception {
    String body = "data: {\"n\":1}\n"
        + "\n"
        + "data: {\"n\":2}\n"
        + "\n"
        + "data: {\"n\":3}\n"
        + "\n"
        + "data: [DONE]\n"
        + "\n";
    StubCall call = new StubCall(Response.success(ResponseBody.create(body, null)));
    RecordingSubscriber subscriber = new RecordingSubscriber();
    AiServiceUtil.streamFlow(call, Map.class, KEEP_ALIVE_MILLIS).subscribe(subscriber);
    call.respond();

    assertTrue(subscriber.done.await(5, TimeUnit.SECONDS));
    assertNull(subscriber.error);
    assertTrue(subscriber.completed);
    assertEquals(List.of(1, 2, 3),
        subscriber.chunks.stream().map(chunk -> chunk.get("n")).collect(Collectors.toList()));
    assertDeliveryThreadsEnded(subscriber);
  }

  /**
   * <p><b>Description:</b> A failed request ends the flow with an error, and the daemon thread that
   * delivered it ends afterwards.</p>
   * <p><b>Bug ID:</b> OPA-7721</p>
   *
   * @author cosmin_duna
   *
   * @throws Exception
   */
  @Test
  public void testErrorDeliveredAndThreadEnds() throws Exception {
    StubCall call = new StubCall(Response.error(500, ResponseBody.create("Server error", null)));
    RecordingSubscriber subscriber = new RecordingSubscriber();
    AiServiceUtil.streamFlow(call, Map.class, KEEP_ALIVE_MILLIS).subscribe(subscriber);
    call.respond();

    assertTrue(subscriber.done.await(5, TimeUnit.SECONDS));
    assertNotNull(subscriber.error);
    assertFalse(subscriber.completed);
    assertTrue(subscriber.chunks.isEmpty());
    assertDeliveryThreadsEnded(subscriber);
  }

  /**
   * Checks that the threads that delivered the signals are named daemons, and ended.
   *
   * @param subscriber The subscriber.
   */
  private static void assertDeliveryThreadsEnded(RecordingSubscriber subscriber) throws InterruptedException {
    assertFalse(subscriber.threads.isEmpty());
    for (Thread thread : subscriber.threads) {
      assertEquals(AiServiceUtil.DELIVERY_THREAD_NAME, thread.getName());
      assertTrue(thread.isDaemon());
      thread.join(5000);
      assertFalse(thread.isAlive(), "The delivery thread is left behind");
    }
  }

  /**
   * A call that answers with the given response when the test asks it to.
   */
  private static class StubCall implements Call<ResponseBody> {

    /**
     * The response.
     */
    private final Response<ResponseBody> response;

    /**
     * The callback given when the call was enqueued.
     */
    private Callback<ResponseBody> callback;

    /**
     * Constructor.
     *
     * @param response The response.
     */
    StubCall(Response<ResponseBody> response) {
      this.response = response;
    }

    @Override
    public Response<ResponseBody> execute() {
      return response;
    }

    @Override
    public void enqueue(Callback<ResponseBody> callback) {
      this.callback = callback;
    }

    /**
     * Gives the response to the callback of the enqueued call.
     */
    void respond() {
      callback.onResponse(this, response);
    }

    @Override
    public boolean isExecuted() {
      return callback != null;
    }

    @Override
    public void cancel() {
      // Nothing to cancel.
    }

    @Override
    public boolean isCanceled() {
      return false;
    }

    @Override
    public Call<ResponseBody> clone() {
      return new StubCall(response);
    }

    @Override
    public Request request() {
      return new Request.Builder().url("http://localhost/").build();
    }

    @Override
    public Timeout timeout() {
      return Timeout.NONE;
    }
  }

  /**
   * Records the signals and the threads that delivered them.
   */
  @SuppressWarnings("rawtypes")
  private static class RecordingSubscriber implements Flow.Subscriber<Map> {

    /**
     * The received chunks.
     */
    final List<Map> chunks = new CopyOnWriteArrayList<>();

    /**
     * The threads that delivered the signals.
     */
    final Set<Thread> threads = ConcurrentHashMap.newKeySet();

    /**
     * Released on completion or error.
     */
    final CountDownLatch done = new CountDownLatch(1);

    /**
     * The received error.
     */
    Throwable error;

    /**
     * <code>true</code> if the completion was received.
     */
    boolean completed;

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
      threads.add(Thread.currentThread());
      subscription.request(Long.MAX_VALUE);
    }

    @Override
    public void onNext(Map item) {
      threads.add(Thread.currentThread());
      chunks.add(item);
    }

    @Override
    public void onError(Throwable throwable) {
      threads.add(Thread.currentThread());
      error = throwable;
      done.countDown();
    }

    @Override
    public void onComplete() {
      threads.add(Thread.currentThread());
      completed = true;
      done.countDown();
    }
  }
}
