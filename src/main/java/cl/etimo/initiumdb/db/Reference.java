package cl.etimo.initiumdb.db;

import java.util.List;

/**
 * A foreign key that the database enforces when rows of the table it references are deleted
 * (DEC-029): the referencing table, whether the delete cascades to it, and the column pairs in key
 * order ({@code columns} of the referencing table, {@code referenced} of the referenced one).
 */
public record Reference(
    StoredTable child, boolean cascade, List<String> columns, List<String> referenced) {}
