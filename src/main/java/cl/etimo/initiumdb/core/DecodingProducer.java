package cl.etimo.initiumdb.core;

import org.dbunit.dataset.DataSetException;
import org.dbunit.dataset.ITableMetaData;
import org.dbunit.dataset.stream.IDataSetConsumer;
import org.dbunit.dataset.stream.IDataSetProducer;

/**
 * Turns the names and text stored in a Flat XML dataset back into what the database holds: the
 * names the dataset lists as encoded are decoded ({@link DatasetNames}), and so are the values of
 * the columns it lists as escaped ({@link DatasetValues}). DBUnit and the apply operations only
 * ever see real table and column names and values.
 */
final class DecodingProducer implements IDataSetProducer, IDataSetConsumer {

  private final IDataSetProducer delegate;
  private final DatasetNames names;
  private final DatasetValues values;
  private IDataSetConsumer consumer;
  private boolean[] escaped;

  DecodingProducer(IDataSetProducer delegate, DatasetNames names, DatasetValues values) {
    this.delegate = delegate;
    this.names = names;
    this.values = values;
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
    escaped = values.columns(metaData);
    consumer.startTable(names.decode(metaData));
  }

  @Override
  public void endTable() throws DataSetException {
    consumer.endTable();
  }

  @Override
  public void row(Object[] row) throws DataSetException {
    if (escaped != null) {
      for (int i = 0; i < row.length && i < escaped.length; i++) {
        if (escaped[i]) {
          row[i] = DatasetValues.decode(row[i]);
        }
      }
    }
    consumer.row(row);
  }
}
