package dk.dbc.dataio.jobstore.service.ejb;

import dk.dbc.commons.jsonb.JSONBContext;
import dk.dbc.commons.jsonb.JSONBException;
import dk.dbc.dataio.commons.testcontainers.Containers;
import dk.dbc.dataio.commons.types.ChunkItem;
import dk.dbc.dataio.commons.types.JobSpecification;
import dk.dbc.dataio.commons.types.Sink;
import dk.dbc.dataio.commons.types.jms.JMSHeader;
import dk.dbc.dataio.commons.utils.test.model.ChunkItemBuilder;
import dk.dbc.dataio.commons.utils.test.model.SinkBuilder;
import dk.dbc.dataio.commons.utils.test.model.SinkContentBuilder;
import dk.dbc.dataio.jobstore.service.entity.ItemEntity;
import dk.dbc.dataio.jobstore.service.entity.JobEntity;
import dk.dbc.dataio.jobstore.service.entity.SinkCacheEntity;
import dk.dbc.dataio.jobstore.types.FlowStoreReference;
import dk.dbc.dataio.jobstore.types.FlowStoreReferences;
import dk.dbc.dataio.jobstore.types.JobStoreException;
import dk.dbc.dataio.jobstore.types.RecordInfo;
import jakarta.jms.JMSConsumer;
import jakarta.jms.JMSContext;
import jakarta.jms.JMSException;
import jakarta.jms.JMSRuntimeException;
import jakarta.jms.Message;
import jakarta.jms.TextMessage;
import net.jodah.failsafe.FailsafeException;
import net.jodah.failsafe.RetryPolicy;
import org.apache.activemq.artemis.jms.client.ActiveMQXAConnectionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Sends chunks through {@link SinkMessageProducerBean} to a real Artemis broker and reads back what
 * a sink would see. Each test sends to a queue of its own, which the broker auto-creates.
 */
class SinkMessageProducerBeanIT {
    private static final String JMSX_GROUP_ID = "JMSXGroupID";
    private static final int JOB_ID = 42;
    private static final int CHUNK_ID = 3;
    private static final long SUBMITTER_ID = 870970;
    private static final int PRIORITY = 7;
    private static final int LARGE_ITEM_SIZE = 300 * 1024;
    private static final long EXPECTED_MESSAGE_TIMEOUT_MS = 5000;
    private static final long SURPLUS_MESSAGE_TIMEOUT_MS = 200;
    private static final long EMPTY_QUEUE_TIMEOUT_MS = 500;

    private static final GenericContainer<?> artemis = startArtemis();
    private static final ActiveMQXAConnectionFactory connectionFactory = new ActiveMQXAConnectionFactory(
            "tcp://" + artemis.getHost() + ":" + artemis.getMappedPort(61616));

    @AfterAll
    static void closeConnectionFactory() {
        connectionFactory.close();
    }

    @Test
    void chunkArrivesCompleteInItemIdOrderWithItsPriorityAndGroups() throws JobStoreException, JMSException {
        String queue = newQueue();
        List<ItemEntity> items = new ArrayList<>();
        for (int itemId = 0; itemId < 10; itemId++) {
            items.add(item(itemId, "record-" + itemId % 3, "item " + itemId));
        }

        bean().send(items, job(queue), PRIORITY);

        List<Message> received = receive(queue, 10, SURPLUS_MESSAGE_TIMEOUT_MS);
        assertThat("number of messages", received.size(), is(10));
        for (short itemId = 0; itemId < received.size(); itemId++) {
            Message message = received.get(itemId);
            assertThat("itemId of message " + itemId, message.getObjectProperty(JMSHeader.itemId.name), is(itemId));
            assertThat("priority of message " + itemId, message.getJMSPriority(), is(PRIORITY));
            assertThat("JMSXGroupID of message " + itemId, message.getStringProperty(JMSX_GROUP_ID),
                    is("record-" + itemId % 3));
        }
    }

    @Test
    void itemFailingToMarshal_leavesNothingOnTheQueue() throws JSONBException, JMSException {
        String queue = newQueue();
        SinkMessageProducerBean bean = bean();
        JSONBContext failsOnThirdItem = spy(new JSONBContext());
        doCallRealMethod()
                .doCallRealMethod()
                .doThrow(new JSONBException("unmarshallable"))
                .when(failsOnThirdItem).marshall(any());
        bean.jsonbContext = failsOnThirdItem;
        List<ItemEntity> items = new ArrayList<>();
        for (int itemId = 0; itemId < 5; itemId++) {
            items.add(item(itemId, "record-" + itemId, "item " + itemId));
        }

        assertThrows(FailsafeException.class, () -> bean.send(items, job(queue), PRIORITY));

        assertThat("messages on the queue", receive(queue, 0, EMPTY_QUEUE_TIMEOUT_MS).size(), is(0));
    }

    @Test
    void chunkWithALargeItem_arrivesCompleteInItemIdOrder() throws JobStoreException, JMSException, JSONBException {
        String queue = newQueue();
        String largeData = "x".repeat(LARGE_ITEM_SIZE);
        List<ItemEntity> items = new ArrayList<>();
        for (int itemId = 0; itemId < 5; itemId++) {
            items.add(item(itemId, "record-" + itemId, itemId == 2 ? largeData : "item " + itemId));
        }

        bean().send(items, job(queue), PRIORITY);

        List<Message> received = receive(queue, 5, SURPLUS_MESSAGE_TIMEOUT_MS);
        assertThat("number of messages", received.size(), is(5));
        for (short itemId = 0; itemId < received.size(); itemId++) {
            assertThat("itemId of message " + itemId,
                    received.get(itemId).getObjectProperty(JMSHeader.itemId.name), is(itemId));
        }
        assertThat("large item body is intact", new JSONBContext().unmarshall(
                ((TextMessage) received.get(2)).getText(), ChunkItem.class).getData().length, is(LARGE_ITEM_SIZE));
    }

    private static GenericContainer<?> startArtemis() {
        GenericContainer<?> container = Containers.ARTEMIS.makeContainer()
                .withExposedPorts(61616);
        container.start();
        return container;
    }

    private SinkMessageProducerBean bean() {
        SinkMessageProducerBean bean = new SinkMessageProducerBean(
                new RetryPolicy<>().handle(JMSRuntimeException.class).withMaxRetries(0));
        bean.connectionFactory = connectionFactory;
        return bean;
    }

    /**
     * Reads the expected number of messages from the queue, and then any further message that
     * arrives within the quiet period
     * <p>
     * {@link SinkMessageProducerBean#send} returns only after its commit, so every message it sent is
     * on the broker when this is called. The long timeout applies only while an expected message is
     * missing, and the quiet period only has to cover the hop from broker to consumer.
     */
    private List<Message> receive(String queue, int expected, long quietPeriodMs) {
        List<Message> received = new ArrayList<>();
        try (JMSContext context = connectionFactory.createContext()) {
            JMSConsumer consumer = context.createConsumer(context.createQueue(queue));
            Message message;
            while (received.size() < expected
                    && (message = consumer.receive(EXPECTED_MESSAGE_TIMEOUT_MS)) != null) {
                received.add(message);
            }
            while ((message = consumer.receive(quietPeriodMs)) != null) {
                received.add(message);
            }
        }
        return received;
    }

    private String newQueue() {
        return "sink::it-" + UUID.randomUUID();
    }

    private JobEntity job(String queue) {
        Sink sink = new SinkBuilder().setContent(new SinkContentBuilder().setQueue(queue).build()).build();
        SinkCacheEntity sinkCacheEntity = mock(SinkCacheEntity.class);
        when(sinkCacheEntity.getSink()).thenReturn(sink);
        FlowStoreReferences flowStoreReferences = new FlowStoreReferences();
        flowStoreReferences.setReference(FlowStoreReferences.Elements.SINK,
                new FlowStoreReference(sink.getId(), sink.getVersion(), sink.getContent().getName()));
        JobEntity job = new JobEntity();
        job.setCachedSink(sinkCacheEntity);
        job.setFlowStoreReferences(flowStoreReferences);
        job.setSpecification(new JobSpecification().withSubmitterId(SUBMITTER_ID));
        return job;
    }

    private ItemEntity item(int itemId, String recordId, String data) {
        return new ItemEntity()
                .withKey(new ItemEntity.Key(JOB_ID, CHUNK_ID, (short) itemId))
                .withProcessingOutcome(new ChunkItemBuilder()
                        .setId(itemId)
                        .setData(data)
                        .setTrackingId(JOB_ID + "/" + CHUNK_ID + "/" + itemId)
                        .build())
                .withRecordInfo(new RecordInfo(recordId));
    }
}
