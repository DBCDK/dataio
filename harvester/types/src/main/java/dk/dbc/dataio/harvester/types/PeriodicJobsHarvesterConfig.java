package dk.dbc.dataio.harvester.types;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dk.dbc.dataio.commons.types.HarvesterToken;

import java.io.Serializable;
import java.util.Date;
import java.util.Objects;
import java.util.Set;

@JsonIgnoreProperties(ignoreUnknown = true)
public class PeriodicJobsHarvesterConfig
        extends HarvesterConfig<PeriodicJobsHarvesterConfig.Content>
        implements Serializable {

    public enum HarvesterType {
        STANDARD,
        DAILY_PROOFING,
        SUBJECT_PROOFING,
        STANDARD_WITH_HOLDINGS,
        /**
         * Harvests like {@link #STANDARD} but fetches each record without authority record expansion,
         * unless the config sets its own record-service parameters, see
         * {@link Content#derivedRecordServiceParams()}.
         * <p>
         * The value is planned for removal once the configs using it set their record-service parameters
         * themselves, see docs/adr/0025-choose-record-service-parameters-per-periodic-jobs-config.md.
         */
        STANDARD_WITHOUT_EXPANSION,
        HAS_COVER_PAGE
    }

    // WITH_HOLDINGS = Only records with holdings are returned
    // WITHOUT_HOLDINGS = Only records without holdings on any agency are returned
    // WITHOUT_OVE = Only records without holdings on OVE/CB agencies are returned
    public enum HoldingsFilter {WITH_HOLDINGS, WITHOUT_HOLDINGS, WITHOUT_OVE}

    /**
     * Agency IDs for OVE libraries (central libraries holding extra copies).
     * The list can be found using
     * <p>
     * curl --request POST \
     * --url http://vipcore.iscrum-vip-extern-test.svc.cloud.dbc.dk/1.0/api/libraryrules \
     * --header 'Content-Type: application/json' \
     * --data '{
     * "libraryRule": [
     * {
     * "name": "regional_obligations",
     * "bool": true
     * }
     * ]
     * }'
     * Maybe the list should be dynamic and loaded on use instead of hard coded, but it is not this day.
     */
    public static final Set<Integer> OVE_AGENCY_IDS = Set.of(
            715700,
            726500,
            746100,
            763000,
            765700,
            785100,
            866000
    );

    public enum PickupType {HTTP, MAIL, FTP, SFTP, ANY_SINK}

    /**
     * Holds record-service parameters for fetching a record collection in a periodic jobs harvester.
     * <p>
     * A harvester applies these values one parameter at a time on top of its default parameters, first those
     * from {@link Content#derivedRecordServiceParams()} and then those from the config's
     * {@code recordServiceParams} field. A non-null component replaces that parameter, and a {@code null}
     * component keeps the value the parameter already has. The harvester's {@code RecordFetcher} does the
     * applying, this type only holds the values.
     *
     * @param expand            whether authority records are expanded into the record
     * @param excludeAutRecords whether authority records are left out of the returned collection
     * @param allowDeleted      whether deleted records are returned
     * @param useParentAgency   whether a DBC enrichment is merged onto the common record with fields 001, 010,
     *                          020, 990, 991 and 996 kept from the common record
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RecordServiceParams(Boolean expand,
                                      Boolean excludeAutRecords,
                                      Boolean allowDeleted,
                                      Boolean useParentAgency) implements Serializable {
        /**
         * Fetches the record as stored, with its authority links intact and its authority records
         * included in the collection.
         */
        public static final RecordServiceParams WITHOUT_EXPANSION =
                new RecordServiceParams(false, false, true, null);
    }

    @JsonCreator
    public PeriodicJobsHarvesterConfig(
            @JsonProperty("id") long id,
            @JsonProperty("version") long version,
            @JsonProperty("content") Content content)
            throws NullPointerException, IllegalArgumentException {
        super(id, version, content);
    }

    public PeriodicJobsHarvesterConfig() {
    }

    @Override
    public String getLogId() {
        return getContent().getName();
    }

    @JsonIgnore
    public String getHarvesterToken() {
        final HarvesterToken token = new HarvesterToken()
                .withHarvesterVariant(HarvesterToken.HarvesterVariant.PERIODIC_JOBS)
                .withId(getId())
                .withVersion(getVersion());
        return token.toString();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Content implements Serializable {
        public Content() {
        }

        private String name;

        private Pickup pickup;

        private String description;

        /**
         * Harvest schedule as standard UNIX crontab expression
         * with five fields minute, hour, day of month, month, and
         * day of week
         *
         * @see <a href="https://github.com/DBCDK/run-schedule">run-schedule</a>
         **/
        private String schedule;

        /**
         * The Solr query that is the basis of this periodic harvest
         */
        private String query;

        private String recordsFromFile;

        /**
         * The Solr collection to query
         */
        private String collection;

        /**
         * Flag Indicating if the configuration is enabled
         */
        @JsonProperty
        private boolean enabled = false;

        private Date timeOfLastHarvest;

        /**
         * JNDI name of raw-repo JDBC resource
         */
        private String resource;

        /**
         * Destination for harvested items
         */
        private String destination;

        /**
         * Format of harvested items
         */
        private String format;

        private String submitterNumber;

        /**
         * Type of harvester
         */
        @JsonProperty
        private HarvesterType harvesterType = HarvesterType.STANDARD;

        /**
         * Contact person eq. mail or initials
         */
        private String contact;

        private HoldingsFilter holdingsFilter;

        private String holdingsSolrUrl;

        private RecordServiceParams recordServiceParams;

        public String getName() {
            return name;
        }

        public Content withName(String name) {
            this.name = name;
            return this;
        }

        public Pickup getPickup() {
            return pickup;
        }

        public Content withPickup(Pickup pickup) {
            this.pickup = pickup;
            return this;
        }

        public String getDescription() {
            return description;
        }

        public Content withDescription(String description) {
            this.description = description;
            return this;
        }

        public String getSchedule() {
            return schedule;
        }

        public Content withSchedule(String schedule) {
            this.schedule = schedule;
            return this;
        }

        public String getQuery() {
            return query;
        }

        public Content withQuery(String query) {
            this.query = query;
            return this;
        }

        public String getRecordsFromFile() {
            return recordsFromFile;
        }

        public Content withRecordsFromFile(String recordsFromFile) {
            this.recordsFromFile = recordsFromFile;
            return this;
        }

        public String getCollection() {
            return collection;
        }

        public Content withCollection(String collection) {
            this.collection = collection;
            return this;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public Content withEnabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public Date getTimeOfLastHarvest() {
            if (timeOfLastHarvest != null) {
                return new Date(timeOfLastHarvest.getTime());
            }
            return null;
        }

        public Content withTimeOfLastHarvest(Date timeOfLastHarvest) {
            if (timeOfLastHarvest != null) {
                this.timeOfLastHarvest = new Date(timeOfLastHarvest.getTime());
            }
            return this;
        }

        public String getResource() {
            return resource;
        }

        public Content withResource(String resource) {
            this.resource = resource;
            return this;
        }

        public String getDestination() {
            return destination;
        }

        public Content withDestination(String destination) {
            this.destination = destination;
            return this;
        }

        public String getFormat() {
            return format;
        }

        public Content withFormat(String format) {
            this.format = format;
            return this;
        }

        public String getSubmitterNumber() {
            return submitterNumber;
        }

        public Content withSubmitterNumber(String submitterNumber) {
            this.submitterNumber = submitterNumber;
            return this;
        }

        public HarvesterType getHarvesterType() {
            return harvesterType;
        }

        public Content withHarvesterType(HarvesterType harvesterType) {
            this.harvesterType = harvesterType;
            return this;
        }

        public String getContact() {
            return contact;
        }

        public Content withContact(String contact) {
            this.contact = contact;
            return this;
        }

        public HoldingsFilter getHoldingsFilter() {
            return holdingsFilter;
        }

        public Content withHoldingsFilter(HoldingsFilter holdingsFilter) {
            this.holdingsFilter = holdingsFilter;
            return this;
        }

        public String getHoldingsSolrUrl() {
            return holdingsSolrUrl;
        }

        public Content withHoldingsSolrUrl(String holdingsSolrUrl) {
            this.holdingsSolrUrl = holdingsSolrUrl;
            return this;
        }

        public RecordServiceParams getRecordServiceParams() {
            return recordServiceParams;
        }

        public Content withRecordServiceParams(RecordServiceParams recordServiceParams) {
            this.recordServiceParams = recordServiceParams;
            return this;
        }

        /**
         * Returns the record-service parameters derived from the harvester type and holdings filter, which
         * the harvester sends in place of its default parameters.
         * <p>
         * {@link HarvesterType#STANDARD_WITHOUT_EXPANSION}, {@link HarvesterType#HAS_COVER_PAGE}, and
         * {@link HarvesterType#STANDARD_WITH_HOLDINGS} with {@link HoldingsFilter#WITHOUT_OVE}, give
         * {@link RecordServiceParams#WITHOUT_EXPANSION}. The holdings filter counts only for the harvester type
         * that applies it. Any other
         * config gives {@code null}, and the harvester keeps its default parameters. The
         * {@code recordServiceParams} field is not consulted, the harvester applies it on top.
         * <p>
         * The plan to set the field on the configs this derivation matches, and then remove the derivation,
         * is described in docs/adr/0025-choose-record-service-parameters-per-periodic-jobs-config.md.
         *
         * @return the derived record-service parameters, or {@code null} for the harvester's default
         */
        public RecordServiceParams derivedRecordServiceParams() {
            if (harvesterType == HarvesterType.STANDARD_WITHOUT_EXPANSION
                    || harvesterType == HarvesterType.HAS_COVER_PAGE
                    || (harvesterType == HarvesterType.STANDARD_WITH_HOLDINGS
                    && holdingsFilter == HoldingsFilter.WITHOUT_OVE)) {
                return RecordServiceParams.WITHOUT_EXPANSION;
            }
            return null;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (o == null || getClass() != o.getClass()) {
                return false;
            }

            Content content = (Content) o;

            if (enabled != content.enabled) {
                return false;
            }
            if (!Objects.equals(name, content.name)) {
                return false;
            }
            if (!Objects.equals(pickup, content.pickup)) {
                return false;
            }
            if (!Objects.equals(description, content.description)) {
                return false;
            }
            if (!Objects.equals(schedule, content.schedule)) {
                return false;
            }
            if (!Objects.equals(query, content.query)) {
                return false;
            }
            if (!Objects.equals(collection, content.collection)) {
                return false;
            }
            if (!Objects.equals(timeOfLastHarvest, content.timeOfLastHarvest)) {
                return false;
            }
            if (!Objects.equals(resource, content.resource)) {
                return false;
            }
            if (!Objects.equals(destination, content.destination)) {
                return false;
            }
            if (!Objects.equals(format, content.format)) {
                return false;
            }
            if (!Objects.equals(submitterNumber, content.submitterNumber)) {
                return false;
            }
            if (harvesterType != content.harvesterType) {
                return false;
            }

            if (!Objects.equals(holdingsFilter, content.holdingsFilter)) {
                return false;
            }

            if (!Objects.equals(holdingsSolrUrl, content.holdingsSolrUrl)) {
                return false;
            }

            if (!Objects.equals(recordServiceParams, content.recordServiceParams)) {
                return false;
            }

            return Objects.equals(contact, content.contact);
        }

        @Override
        public int hashCode() {
            int result = name != null ? name.hashCode() : 0;
            result = 31 * result + (pickup != null ? pickup.hashCode() : 0);
            result = 31 * result + (description != null ? description.hashCode() : 0);
            result = 31 * result + (schedule != null ? schedule.hashCode() : 0);
            result = 31 * result + (query != null ? query.hashCode() : 0);
            result = 31 * result + (collection != null ? collection.hashCode() : 0);
            result = 31 * result + (enabled ? 1 : 0);
            result = 31 * result + (timeOfLastHarvest != null ? timeOfLastHarvest.hashCode() : 0);
            result = 31 * result + (resource != null ? resource.hashCode() : 0);
            result = 31 * result + (destination != null ? destination.hashCode() : 0);
            result = 31 * result + (format != null ? format.hashCode() : 0);
            result = 31 * result + (submitterNumber != null ? submitterNumber.hashCode() : 0);
            result = 31 * result + (harvesterType != null ? harvesterType.hashCode() : 0);
            result = 31 * result + (contact != null ? contact.hashCode() : 0);
            result = 31 * result + (holdingsFilter != null ? holdingsFilter.hashCode() : 0);
            result = 31 * result + (holdingsSolrUrl != null ? holdingsSolrUrl.hashCode() : 0);
            result = 31 * result + (recordServiceParams != null ? recordServiceParams.hashCode() : 0);
            return result;
        }

        @Override
        public String toString() {
            return "Content{" +
                    "name='" + name + '\'' +
                    ", pickup='" + pickup + '\'' +
                    ", description='" + description + '\'' +
                    ", schedule='" + schedule + '\'' +
                    ", query='" + query + '\'' +
                    ", collection='" + collection + '\'' +
                    ", enabled=" + enabled +
                    ", timeOfLastHarvest=" + timeOfLastHarvest +
                    ", resource='" + resource + '\'' +
                    ", destination='" + destination + '\'' +
                    ", format='" + format + '\'' +
                    ", submitterNumber='" + submitterNumber + '\'' +
                    ", harvesterType=" + harvesterType +
                    ", contact='" + contact + '\'' +
                    ", recordServiceParams=" + recordServiceParams +
                    '}';
        }
    }
}
