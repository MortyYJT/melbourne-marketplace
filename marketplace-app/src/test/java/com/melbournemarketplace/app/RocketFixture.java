package com.melbournemarketplace.app;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.Collection;
import java.util.UUID;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.common.message.MessageQueue;
import org.apache.rocketmq.client.consumer.DefaultLitePullConsumer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;

final class RocketFixture implements AutoCloseable {
    private static final String IMAGE = "apache/rocketmq:5.3.2";
    final String topic = "outbox_" + UUID.randomUUID().toString().replace("-", "");
    final Network network = Network.newNetwork();
    final GenericContainer<?> names = new GenericContainer<>(IMAGE)
            .withNetwork(network).withNetworkAliases("namesrv")
            .withExposedPorts(9876)
            .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPublishAllPorts(false)
                    .withPortBindings(new PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(9876))))
            .withEnv("JAVA_OPT_EXT", "-Xms32m -Xmx48m -Xmn16m -XX:-UseConcMarkSweepGC -XX:+UseSerialGC "
                    + "-XX:MaxDirectMemorySize=16m -XX:ActiveProcessorCount=2")
            .withCommand("sh", "mqnamesrv")
            .waitingFor(Wait.forLogMessage(".*Name Server boot success.*\\n", 1));
    final GenericContainer<?> broker = new GenericContainer<>(IMAGE).withNetwork(network);
    final DefaultLitePullConsumer observer = new DefaultLitePullConsumer("observe_" + topic);
    int port;

    String address() {
        return "127.0.0.1:" + names.getMappedPort(9876);
    }

    void start() throws Exception {
        names.start();
        // RocketMQ returns the advertised listener in its routes. Use the same random port on both sides.
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        String config = """
                brokerName=outbox
                brokerIP1=127.0.0.1
                listenPort=%d
                registerNameServerPeriod=5000
                autoCreateTopicEnable=false
                timerWheelEnable=true
                timerPrecisionMs=100
                timerMaxDelaySec=86400
                mappedFileSizeCommitLog=16777216
                mappedFileSizeConsumeQueue=300000
                timerLogFileSize=16777216
                """.formatted(port);
        broker.withExposedPorts(port)
                .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPublishAllPorts(false)
                        .withPortBindings(new PortBinding(Ports.Binding.bindIpAndPort("127.0.0.1", port),
                                ExposedPort.tcp(port))))
                .withEnv("NAMESRV_ADDR", "namesrv:9876")
                .withEnv("JAVA_OPT_EXT", "-Xms96m -Xmx128m -Xmn32m -XX:-UseG1GC -XX:+UseSerialGC "
                        + "-XX:MaxDirectMemorySize=64m -XX:ActiveProcessorCount=2")
                .withCopyToContainer(Transferable.of(config), "/tmp/outbox.conf")
                .withCommand("sh", "mqbroker", "-c", "/tmp/outbox.conf")
                .waitingFor(Wait.forLogMessage(".*The broker.*boot success.*\\n", 1))
                .withStartupTimeout(Duration.ofMinutes(2)).start();
        var created = broker.execInContainer("env", "JAVA_OPT_EXT=-Xms32m -Xmx64m", "sh", "mqadmin",
                "updateTopic", "-n", "namesrv:9876", "-b", "127.0.0.1:" + port, "-t", topic, "-r", "1", "-w", "1");
        if (created.getExitCode() != 0 || !created.getStdout().contains("success")) throw new IOException("Unable to create isolated topic");
        observer.setNamesrvAddr(address());
        observer.setVipChannelEnabled(false);
        observer.setInstanceName(topic);
        observer.setAutoCommit(false);
        observer.start();
        var queues = routes();
        observer.assign(queues);
        for (var queue : queues) observer.seekToBegin(queue);
    }

    private Collection<MessageQueue> routes() throws Exception {
        // The admin command can finish before the broker advertises the new topic.
        for (int retry = 0; ; retry++) {
            try {
                return observer.fetchMessageQueues(topic);
            } catch (MQClientException unavailable) {
                if (retry == 3) throw unavailable;
                Thread.sleep(2000L << retry);
            }
        }
    }

    @Override
    public void close() {
        observer.shutdown();
        broker.stop();
        names.stop();
        network.close();
    }
}
