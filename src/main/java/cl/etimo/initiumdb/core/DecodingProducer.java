package cl.etimo.initiumdb.core;

import org.dbunit.dataset.DataSetException;
import org.dbunit.dataset.ITableMetaData;
import org.dbunit.dataset.stream.IDataSetConsumer;
import org.dbunit.dataset.stream.IDataSetProducer;

/**
 * Turns the names stored in a Flat XML dataset back into the names the database knows ({@link
 * DatasetNames}): the names the dataset lists as encoded are decoded, so DBUnit and the apply
 * operations only ever see real table and column names. Rows pass through unchanged.
 */
final class DecodingProducer implements IDataSetProducer, IDataSetConsumer {

  private final IDataSetProducer delegate;
  private final DatasetNames names;
  private IDataSetConsumer consumer;

  DecodingProducer(IDataSetProducer delegate, DatasetNames names) {
    this.delegate = delegate;
    this.names = names;
  }

  @Override
  public void setConsumer(IDataSetConsumer consumer) throws DataSetException {
    this.consumer = consumer;
    delegate.setConsumer(this);
  }

  @Override
  public void produce() throws DataSetException {
    delegate.produce();
  }

  @Override
  public void startDataSet() throws DataSetException {
    consumer.startDataSet();
  }

  @Override
  public void endDataSet() throws DataSetException {
    consumer.endDataSet();
  }

  @Override
  public void startTable(ITableMetaData metaData) throws DataSetException {
    consumer.startTable(names.decode(metaData));
  }

  @Override
  public void endTable() throws DataSetException {
    consumer.endTable();
  }

  @Override
  public void row(Object[] values) throws DataSetException {
    consumer.row(values);
  }
}
