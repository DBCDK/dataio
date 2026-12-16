package dk.dbc.dataio.harvester.types;

import dk.dbc.commons.jsonb.JSONBContext;
import dk.dbc.commons.jsonb.JSONBException;
import org.junit.jupiter.api.Test;

import java.util.Date;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;

public class PeriodicJobsHarvesterConfigTest {
    private final JSONBContext jsonbContext = new JSONBContext();

    @Test
    public void defaults() throws JSONBException {
        final PeriodicJobsHarvesterConfig config = new PeriodicJobsHarvesterConfig(1, 2,
                new PeriodicJobsHarvesterConfig.Content());
        final String configAsString = jsonbContext.marshall(config);

        final PeriodicJobsHarvesterConfig configFromString =
                jsonbContext.unmarshall(configAsString, PeriodicJobsHarvesterConfig.class);
        assertThat("config unmarshalling", configFromString,
                is(config));
        assertThat("enabled default", configFromString.getContent().isEnabled(),
                is(false));
        assertThat("harvester type default", configFromString.getContent().getHarvesterType(),
                is(PeriodicJobsHarvesterConfig.HarvesterType.STANDARD));
    }

    @Test
    public void marshalling() throws JSONBException {
        final PeriodicJobsHarvesterConfig config = new PeriodicJobsHarvesterConfig(1, 2,
                new PeriodicJobsHarvesterConfig.Content()
                        .withName("-name-")
                        .withDescription("-description-")
                        .withSchedule("* * * * *")
                        .withQuery("*:*")
                        .withCollection("-collection-")
                        .withTimeOfLastHarvest(new Date())
                        .withResource("-resource-")
                        .withDestination("-destination-")
                        .withFormat("-format-")
                        .withSubmitterNumber("-submitter-")
                        .withHarvesterType(PeriodicJobsHarvesterConfig.HarvesterType.SUBJECT_PROOFING)
                        .withContact("-contact-")
                        .withEnabled(true)
        );
        final String configAsString = jsonbContext.marshall(config);

        final PeriodicJobsHarvesterConfig configFromString =
                jsonbContext.unmarshall(configAsString, PeriodicJobsHarvesterConfig.class);
        assertThat(configFromString, is(config));
    }

    @Test
    void derivedRecordServiceParamsWithoutExpansionForStandardWithoutExpansion() {
        final PeriodicJobsHarvesterConfig.Content content = new PeriodicJobsHarvesterConfig.Content()
                .withHarvesterType(PeriodicJobsHarvesterConfig.HarvesterType.STANDARD_WITHOUT_EXPANSION)
                .withHoldingsFilter(PeriodicJobsHarvesterConfig.HoldingsFilter.WITH_HOLDINGS);
        assertThat(content.derivedRecordServiceParams(),
                is(PeriodicJobsHarvesterConfig.RecordServiceParams.WITHOUT_EXPANSION));
    }

    @Test
    void derivedRecordServiceParamsWithoutExpansionForHasCoverPage() {
        final PeriodicJobsHarvesterConfig.Content content = new PeriodicJobsHarvesterConfig.Content()
                .withHarvesterType(PeriodicJobsHarvesterConfig.HarvesterType.HAS_COVER_PAGE);
        assertThat(content.derivedRecordServiceParams(),
                is(PeriodicJobsHarvesterConfig.RecordServiceParams.WITHOUT_EXPANSION));
    }

    @Test
    void derivedRecordServiceParamsWithoutExpansionForWithoutOve() {
        final PeriodicJobsHarvesterConfig.Content content = new PeriodicJobsHarvesterConfig.Content()
                .withHarvesterType(PeriodicJobsHarvesterConfig.HarvesterType.STANDARD_WITH_HOLDINGS)
                .withHoldingsFilter(PeriodicJobsHarvesterConfig.HoldingsFilter.WITHOUT_OVE);
        assertThat(content.derivedRecordServiceParams(),
                is(PeriodicJobsHarvesterConfig.RecordServiceParams.WITHOUT_EXPANSION));
    }

    @Test
    void derivedRecordServiceParamsNullForWithoutOveOnOtherType() {
        final PeriodicJobsHarvesterConfig.Content content = new PeriodicJobsHarvesterConfig.Content()
                .withHarvesterType(PeriodicJobsHarvesterConfig.HarvesterType.STANDARD)
                .withHoldingsFilter(PeriodicJobsHarvesterConfig.HoldingsFilter.WITHOUT_OVE);
        assertThat(content.derivedRecordServiceParams(), is(nullValue()));
    }

    @Test
    void derivedRecordServiceParamsNullForWithoutHoldings() {
        final PeriodicJobsHarvesterConfig.Content content = new PeriodicJobsHarvesterConfig.Content()
                .withHarvesterType(PeriodicJobsHarvesterConfig.HarvesterType.STANDARD_WITH_HOLDINGS)
                .withHoldingsFilter(PeriodicJobsHarvesterConfig.HoldingsFilter.WITHOUT_HOLDINGS);
        assertThat(content.derivedRecordServiceParams(), is(nullValue()));
    }

    @Test
    void derivedRecordServiceParamsNullForStandard() {
        final PeriodicJobsHarvesterConfig.Content content = new PeriodicJobsHarvesterConfig.Content();
        assertThat(content.derivedRecordServiceParams(), is(nullValue()));
    }

    @Test
    void derivedRecordServiceParamsIgnoresConfiguredField() {
        final PeriodicJobsHarvesterConfig.Content content = new PeriodicJobsHarvesterConfig.Content()
                .withHarvesterType(PeriodicJobsHarvesterConfig.HarvesterType.STANDARD_WITHOUT_EXPANSION)
                .withRecordServiceParams(new PeriodicJobsHarvesterConfig.RecordServiceParams(true, null, false, null));
        assertThat(content.derivedRecordServiceParams(),
                is(PeriodicJobsHarvesterConfig.RecordServiceParams.WITHOUT_EXPANSION));
    }

    @Test
    void recordServiceParamsMarshalling() throws JSONBException {
        final PeriodicJobsHarvesterConfig config = new PeriodicJobsHarvesterConfig(1, 2,
                new PeriodicJobsHarvesterConfig.Content()
                        .withRecordServiceParams(
                                new PeriodicJobsHarvesterConfig.RecordServiceParams(false, null, true, null)));
        final String configAsString = jsonbContext.marshall(config);

        assertThat("null components omitted",
                jsonbContext.getJsonTree(configAsString).get("content").get("recordServiceParams"),
                is(jsonbContext.getJsonTree("{\"expand\": false, \"allowDeleted\": true}")));
        assertThat("unmarshalled", jsonbContext.unmarshall(configAsString, PeriodicJobsHarvesterConfig.class),
                is(config));
    }

    @Test
    void contentEqualityIncludesRecordServiceParams() {
        final PeriodicJobsHarvesterConfig.Content content = new PeriodicJobsHarvesterConfig.Content()
                .withName("-name-");
        final PeriodicJobsHarvesterConfig.Content contentWithParams = new PeriodicJobsHarvesterConfig.Content()
                .withName("-name-")
                .withRecordServiceParams(
                        new PeriodicJobsHarvesterConfig.RecordServiceParams(false, null, null, null));
        assertThat("equals", contentWithParams, is(not(content)));
        assertThat("hashCode", contentWithParams.hashCode(), is(not(content.hashCode())));
    }

    @Test
    void recordServiceParamsUnmarshallingIgnoresUnknownKeys() throws JSONBException {
        final PeriodicJobsHarvesterConfig.Content content = jsonbContext.unmarshall(
                "{\"recordServiceParams\": {\"expand\": false, \"futureParam\": true}}",
                PeriodicJobsHarvesterConfig.Content.class);
        assertThat(content.getRecordServiceParams(),
                is(new PeriodicJobsHarvesterConfig.RecordServiceParams(false, null, null, null)));
    }

    @Test
    void storedContentWithoutRecordServiceParamsIsUnchangedByRoundTrip() throws JSONBException {
        final String stored = "{\"name\": \"Remove OVE codes\", " +
                "\"query\": \"marc.001b:870970 AND term.kk:OVE*\", \"format\": \"removeOVE\", " +
                "\"contact\": \"-contact-\", \"enabled\": false, \"resource\": \"jdbc/dataio/rawrepo-cisterne\", " +
                "\"schedule\": \"44 03 * * 2\", \"collection\": \"cisterne-basis-searcher\", " +
                "\"description\": \"-description-\", \"destination\": \"rr-cisterne\", " +
                "\"harvesterType\": \"STANDARD_WITH_HOLDINGS\", \"holdingsFilter\": \"WITHOUT_OVE\", " +
                "\"holdingsSolrUrl\": \"http://holdings\", \"submitterNumber\": \"870970\", " +
                "\"timeOfLastHarvest\": 1796697840106}";

        final String marshalled = jsonbContext.marshall(
                jsonbContext.unmarshall(stored, PeriodicJobsHarvesterConfig.Content.class));

        assertThat(jsonbContext.getJsonTree(marshalled), is(jsonbContext.getJsonTree(stored)));
    }

    @Test
    public void getHarvesterToken() {
        final PeriodicJobsHarvesterConfig config = new PeriodicJobsHarvesterConfig(1, 2,
                new PeriodicJobsHarvesterConfig.Content());
        assertThat(config.getHarvesterToken(), is("periodic-jobs:1:2"));
    }
}
