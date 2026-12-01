package dk.dbc.dataio.commons.partioner;

import dk.dbc.commons.addi.AddiRecord;
import dk.dbc.dataio.commons.MarcRecordInfoBuilder;
import dk.dbc.dataio.commons.types.AddiMetaData;
import dk.dbc.dataio.commons.types.ChunkItem;
import dk.dbc.dataio.commons.utils.lang.StringUtil;
import dk.dbc.dataio.jobstore.types.InvalidEncodingException;
import dk.dbc.dataio.jobstore.types.InvalidRecordException;
import dk.dbc.dataio.jobstore.types.MarcRecordInfo;
import dk.dbc.dataio.jobstore.types.RecordInfo;
import dk.dbc.dataio.jobstore.types.UnrecoverableDataException;
import dk.dbc.marc.binding.MarcRecord;
import dk.dbc.marc.reader.MarcReaderException;
import dk.dbc.marc.reader.MarcReaderInvalidRecordException;
import dk.dbc.marc.reader.MarcXchangeV1Reader;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Optional;

/**
 * A partitioner of Addi records read from an {@link InputStream} containing MarcXchange documents
 * <pre>
 * {@code
 *
 * final DataPartitioner dataPartitioner = MarcXchangeAddiDataPartitioner.newInstance(inputStream, encoding);
 * for(DataPartitionerResult recordWrapper : dataPartitioner) {
 *     // do something with record.
 * }
 * }
 * </pre>
 * As can be seen in the above example, the MarcXchangeAddiDataPartitioner.newInstance() method returns
 * a {@link DataPartitioner}, enabling you to step through the results one at a time.
 * Also note, that if a fatal error occurs while reading the input stream, a {@link UnrecoverableDataException} or
 * sub type thereof is thrown. {@link UnrecoverableDataException} is a {@link RuntimeException} since the
 * {@link Iterable} interface all DataPartitioner implementations must implement does not allow checked exceptions
 * to be thrown.
 */
public class MarcXchangeAddiDataPartitioner extends AddiDataPartitioner {
    /**
     * Creates new instance of DataPartitioner for Addi records containing marcXchange content
     *
     * @param inputStream  stream from which addi records can be read
     * @param encodingName encoding specified in job specification
     * @return new instance of MarcXchangeAddiDataPartitioner
     * @throws NullPointerException     if given null-valued argument
     * @throws IllegalArgumentException if given empty valued encoding argument or if given stream is incompatible with AddiReader
     * @throws InvalidEncodingException if encoding can not be deduced from given encoding name
     */
    public static MarcXchangeAddiDataPartitioner newInstance(InputStream inputStream, String encodingName)
            throws NullPointerException, IllegalArgumentException, InvalidEncodingException {
        return new MarcXchangeAddiDataPartitioner(inputStream, encodingName);
    }

    private MarcXchangeAddiDataPartitioner(InputStream inputStream, String encodingName)
            throws NullPointerException, IllegalArgumentException, InvalidEncodingException {
        super(inputStream, encodingName);
    }

    @Override
    ChunkItem.Type[] getChunkItemType() {
        return new ChunkItem.Type[]{ChunkItem.Type.ADDI, ChunkItem.Type.MARCXCHANGE};
    }

    @Override
    Optional<RecordInfo> getRecordInfo(AddiMetaData addiMetaData, AddiRecord addiRecord)
            throws InvalidRecordException {
        if (addiMetaData.diagnostic() == null && addiRecord.getContentData() != null) {
            try {
                final MarcXchangeV1Reader marcReader = new MarcXchangeV1Reader(getInputStream(addiRecord.getContentData()), getEncoding());
                final Optional<MarcRecordInfo> marcRecordInfo = findTargetRecordInfo(marcReader, addiMetaData.bibliographicRecordId());
                if (marcRecordInfo.isPresent()) {
                    return Optional.of(marcRecordInfo.get());
                }
            } catch (MarcReaderInvalidRecordException e) {
                throw new InvalidRecordException(e.getMessage(), e);
            } catch (MarcReaderException e) {
                throw new IllegalArgumentException("MARC record info could not be created. ", e);
            }
        }
        return super.getRecordInfo(addiMetaData, addiRecord);
    }

    /**
     * Returns the record info of the record whose id equals the given bibliographic record id.
     * Reads the content one record at a time and stops at the first match, so records after
     * the match are never parsed. Uses the first record when the id is null or no record
     * matches it.
     *
     * @param marcReader            reader positioned at the start of the ADDI content
     * @param bibliographicRecordId id of the record the ADDI item is about, or null
     * @return record info of the matching record, of the first record, or empty if the content holds no records
     * @throws MarcReaderException if a record read before the match is invalid or not parseable
     */
    private Optional<MarcRecordInfo> findTargetRecordInfo(MarcXchangeV1Reader marcReader, String bibliographicRecordId)
            throws MarcReaderException {
        final MarcRecordInfoBuilder marcRecordInfoBuilder = new MarcRecordInfoBuilder();
        final String targetId = bibliographicRecordId != null ? StringUtil.removeWhitespace(bibliographicRecordId) : null;
        final MarcRecord firstRecord = marcReader.read();
        if (firstRecord == null) {
            return Optional.empty();
        }
        final Optional<MarcRecordInfo> firstRecordInfo = marcRecordInfoBuilder.parse(firstRecord);
        if (targetId == null || hasId(firstRecordInfo, targetId)) {
            return firstRecordInfo;
        }
        MarcRecord marcRecord;
        while ((marcRecord = marcReader.read()) != null) {
            final Optional<MarcRecordInfo> recordInfo = marcRecordInfoBuilder.parse(marcRecord);
            if (hasId(recordInfo, targetId)) {
                return recordInfo;
            }
        }
        return firstRecordInfo;
    }

    private boolean hasId(Optional<MarcRecordInfo> recordInfo, String id) {
        return recordInfo.isPresent() && id.equals(recordInfo.get().getId());
    }

    private BufferedInputStream getInputStream(byte[] data) {
        return new BufferedInputStream(new ByteArrayInputStream(data));
    }
}
