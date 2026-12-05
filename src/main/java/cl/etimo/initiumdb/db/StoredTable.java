package cl.etimo.initiumdb.db;

/**
 * A table as the data dictionary names it: its schema and its name, both exactly as stored. The
 * table an unqualified name of the case reaches, which may lie in another schema (DEC-029).
 */
public record StoredTable(String schema, String name) {}
