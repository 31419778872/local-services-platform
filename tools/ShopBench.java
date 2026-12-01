import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 商铺查询压测小工具（JDK 17 单文件运行，无需任何依赖）
 * 用法：java ShopBench.java <url> <threads> <perThread> <warmupRequests>
 * 输出：总请求数、错误数、耗时、QPS、avg/p50/p95/p99/max
 */
public class ShopBench {

    public static void main(String[] args) throws Exception {
        String url = args[0];
        int threads = Integer.parseInt(args[1]);
        int perThread = Integer.parseInt(args[2]);
        int warmup = Integer.parseInt(args[3]);

        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2))
                .build();

        // 预热：串行请求，填满缓存后再开始计量
        for (int i = 0; i < warmup; i++) {
            client.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                    HttpResponse.BodyHandlers.discarding());
        }

        int total = threads * perThread;
        long[] latencies = new long[total];
        AtomicInteger errors = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        long s = System.nanoTime();
                        HttpResponse<String> resp = client.send(
                                HttpRequest.newBuilder(URI.create(url))
                                        .timeout(Duration.ofSeconds(5)).GET().build(),
                                HttpResponse.BodyHandlers.ofString());
                        long e = System.nanoTime();
                        latencies[tid * perThread + i] = (e - s) / 1000;
                        if (resp.statusCode() != 200) {
                            errors.incrementAndGet();
                        }
                    }
                } catch (Exception ex) {
                    errors.addAndGet(perThread);
                } finally {
                    done.countDown();
                }
            });
        }

        ready.await();
        long startNs = System.nanoTime();
        start.countDown();
        done.await();
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;
        pool.shutdown();
        Arrays.sort(latencies);

        System.out.printf("requests=%d errors=%d elapsed=%dms qps=%.1f%n",
                total, errors.get(), elapsedMs, total * 1000.0 / Math.max(1, elapsedMs));
        System.out.printf("avg=%.2fms p50=%.2fms p95=%.2fms p99=%.2fms max=%.2fms%n",
                Arrays.stream(latencies).average().orElse(0) / 1000.0,
                latencies[(int) (total * 0.50)] / 1000.0,
                latencies[(int) (total * 0.95)] / 1000.0,
                latencies[(int) Math.min(total - 1, total * 0.99)] / 1000.0,
                latencies[total - 1] / 1000.0);
    }
}
