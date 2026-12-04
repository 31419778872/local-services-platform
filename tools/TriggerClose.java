import org.redisson.Redisson;
import org.redisson.api.RBlockingQueue;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;

/**
 * 测试工具：向订单超时阻塞队列直接投递 orderId，
 * 让 OrderTimeoutService 立即消费并执行 closeOrderAndRestoreStock，
 * 用于验证"不等待 15 秒超时、手动触发关单"时 Redis 库存与标记是否立即回补。
 */
public class TriggerClose {
    public static void main(String[] args) {
        if (args.length < 1) {
            throw new IllegalArgumentException("usage: TriggerClose <orderId>");
        }
        Config config = new Config();
        config.useSingleServer().setAddress("redis://127.0.0.1:6379");
        RedissonClient client = Redisson.create(config);
        try {
            RBlockingQueue<Long> queue = client.getBlockingQueue("order:timeout");
            queue.add(Long.parseLong(args[0]));
            System.out.println("pushed orderId=" + args[0] + " to blocking queue order:timeout");
        } finally {
            client.shutdown();
        }
    }
}
