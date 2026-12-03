@file:OptIn(InternalRekordsApi::class)

package io.github.denisshakinov.rekords.sql

import io.github.denisshakinov.rekords.core.FieldWithType
import io.github.denisshakinov.rekords.core.Filter
import io.github.denisshakinov.rekords.core.InternalRekordsApi
import io.github.denisshakinov.rekords.core.PrimitiveRekordValue
import io.github.denisshakinov.rekords.core.RekordKType
import io.github.denisshakinov.rekords.core.RekordListKType
import io.github.denisshakinov.rekords.core.RekordsSchemaEditor
import io.github.denisshakinov.rekords.core.allFields
import io.github.denisshakinov.rekords.core.elementAllFields
import io.github.denisshakinov.rekords.core.elementRekordType
import io.github.denisshakinov.rekords.core.field
import io.github.denisshakinov.rekords.core.fullTextTerms
import io.github.denisshakinov.rekords.core.rekordSchema
import io.github.denisshakinov.rekords.core.rekordType
import io.github.denisshakinov.rekords.core.toStoredValue
import io.github.denisshakinov.rekords.core.type
import kotlin.reflect.KClass

class SQLRekordsSchemaEditor(
    private val connection: suspend () -> SQLConnection,
) : RekordsSchemaEditor() {

    override suspend fun version(): Int {
        ensureMetaTable()
        return connection().select(
            tableName = META_TABLE,
            columnNames = listOf(VALUE_COLUMN),
            condition = Filter.Equals(KEY_COLUMN, VERSION_KEY).toSQLCondition(META_TABLE),
            limit = 1,
        ).firstStringValue()?.toInt() ?: 0
    }

    override suspend fun updateVersion(newVersion: Int) {
        ensureMetaTable()
        connection().upsert(
            tableName = META_TABLE,
            values = mapOf(
                KEY_COLUMN to VERSION_KEY,
                VALUE_COLUMN to newVersion.toString(),
            ),
            condition = Filter.Equals(KEY_COLUMN, VERSION_KEY).toSQLCondition(META_TABLE),
        )
    }

    override suspend fun largestGeneratedId(rekordType: String): Long {
        ensureMetaTable()
        return connection().select(
            tableName = META_TABLE,
            columnNames = listOf(VALUE_COLUMN),
            condition = Filter.Equals(KEY_COLUMN, generatedIdKey(rekordType)).toSQLCondition(META_TABLE),
            limit = 1,
        ).firstStringValue()?.toLong() ?: 0L
    }

    override suspend fun updateLargestGeneratedId(rekordType: String, largest: Long) {
        ensureMetaTable()
        val key = generatedIdKey(rekordType)
        connection().upsert(
            tableName = META_TABLE,
            values = mapOf(
                KEY_COLUMN to key,
                VALUE_COLUMN to largest.toString(),
            ),
            condition = Filter.Equals(KEY_COLUMN, key).toSQLCondition(META_TABLE),
        )
    }

    /** The key the largest number given to a generated id of [rekordType] is kept under. */
    private fun generatedIdKey(rekordType: String): String = "$GENERATED_ID_KEY_PREFIX$rekordType"

    override suspend fun addRekordType(rekordClass: KClass<*>) {
        val tableName = rekordClass.rekordType()
        val fields = rekordClass.allFields()
        val columns = mutableListOf<SQLColumn>()
        val indices = mutableListOf<String>()
        // Read before any table is built: a junction table is keyed by the ids of its parent, and
        // a list field declared ahead of them would otherwise be given only the ids that had been
        // walked past by then.
        val parentIdColumns: List<Pair<String, SQLType>> = fields.idColumns()
        // A rekord held by a field is referred to by columns named after the field and the ids of
        // the rekord, which another field may be named as already.
        val columnFields = mutableMapOf<String, String>()
        fun addColumn(column: SQLColumn, fieldName: String) {
            val otherFieldName: String? = columnFields.put(column.name, fieldName)
            require(otherFieldName == null) {
                "$otherFieldName and $fieldName of $tableName would both be kept in the column " +
                    "${column.name}: rename one of them."
            }
            columns.add(column)
        }

        for ((fieldAnnotation, fieldType) in fields) {
            when (fieldType) {
                is RekordListKType ->
                    createJunctionTable(tableName, fieldAnnotation.name, parentIdColumns, fieldType)
                // An id holding a rekord is the key of that rekord, kept in the columns referring
                // to it - which are then part of this table's key as well.
                is RekordKType ->
                    fieldType.allFields().idColumns().forEach { (childColumn, sqlType) ->
                        val nullable = if (fieldType.isMarkedNullable) sqlType.asNullable() else sqlType
                        addColumn(
                            SQLColumn("${fieldAnnotation.name}_$childColumn", isPrimaryKey = fieldAnnotation.id, nullable),
                            fieldAnnotation.name,
                        )
                    }
                else -> {
                    addColumn((fieldAnnotation to fieldType).toSqlColumn(), fieldAnnotation.name)
                    if (fieldAnnotation.searchable) indices.add(fieldAnnotation.name)
                    if (fieldAnnotation.fullText) {
                        addColumn(SQLColumn(fullTextColumn(fieldAnnotation.name), isPrimaryKey = false, SQLType.TextNullable), fieldAnnotation.name)
                    }
                }
            }
        }
        connection().createTable(tableName, columns, indices)
    }

    private suspend fun createJunctionTable(
        parentRekordType: String,
        fieldName: String,
        parentIdColumns: List<Pair<String, SQLType>>,
        listKType: RekordListKType,
    ) {
        val childRekordType = listKType.elementRekordType()
        val columns = buildList {
            parentIdColumns.forEach { (column, sqlType) ->
                add(SQLColumn("${parentRekordType}_$column", isPrimaryKey = true, sqlType))
            }
            listKType.elementAllFields().idColumns().forEach { (childColumn, sqlType) ->
                add(SQLColumn("${childRekordType}_$childColumn", isPrimaryKey = true, sqlType))
            }
        }
        connection().createTable("${parentRekordType}_${fieldName}", columns)
    }

    override suspend fun removeRekordType(rekordType: String) {
        listFields(rekordType)
            .forEach { connection().rawQuery("DROP TABLE IF EXISTS ${rekordType}_${it.field.name}") }
        connection().rawQuery("DROP TABLE IF EXISTS $rekordType")
    }

    /**
     * Renames the table of [oldRekordType], and the columns its ids are kept in wherever they are
     * named after it: in the junction tables of the lists holding its rekords, and in those of its
     * own lists.
     *
     * The schema a migration runs for knows the type by [newRekordType], unless the type is renamed
     * on its way to that name - as one renamed twice is - so its fields are read under either.
     */
    override suspend fun renameRekordType(oldRekordType: String, newRekordType: String) {
        val typeSchema = rekordSchema(newRekordType).ifEmpty { rekordSchema(oldRekordType) }.values
        val idColumnRenames = typeSchema.idColumns()
            .associate { (column, _) -> "${oldRekordType}_$column" to "${newRekordType}_$column" }
        if (idColumnRenames.isNotEmpty()) {
            schema.rekordTypes.forEach { parentClass ->
                val parentType = parentClass.rekordType()
                parentClass.allFields()
                    .filter { (_, ktype) ->
                        ktype is RekordListKType && ktype.elementRekordType() in setOf(oldRekordType, newRekordType)
                    }
                    .forEach { (field, _) ->
                        recreateTable("${parentType}_${field.name}", columnRenames = idColumnRenames)
                    }
            }
        }
        connection().rawQuery("ALTER TABLE $oldRekordType RENAME TO $newRekordType")
        typeSchema
            .filter { it.type is RekordListKType }
            .forEach { (field, _) ->
                val junctionTable = "${newRekordType}_${field.name}"
                connection().rawQuery("ALTER TABLE ${oldRekordType}_${field.name} RENAME TO $junctionTable")
                if (idColumnRenames.isNotEmpty()) recreateTable(junctionTable, columnRenames = idColumnRenames)
            }
    }

    override suspend fun addField(
        rekordType: String,
        field: FieldWithType,
        defaultValue: PrimitiveRekordValue?,
    ) {
        val column = field.toSqlColumn()
        val storedValue = defaultValue.toStoredValue()
        require(storedValue == null || column.type.holds(storedValue)) {
            "$defaultValue cannot be the default value of ${field.field.name} in $rekordType"
        }
        // The column is left without a DEFAULT either way, as one the table was created with is:
        // with one, a rekord written without the field would be filled in rather than not stored.
        val fillValue = storedValue ?: column.type.noneValue()
        if (!column.type.isNullable) {
            // SQLite only adds a NOT NULL column with a DEFAULT, so the table is rebuilt instead.
            recreateTable(rekordType, columnsToAdd = listOf(column to checkNotNull(fillValue)))
        } else {
            connection().rawQuery(
                "ALTER TABLE $rekordType ADD COLUMN ${column.name} ${column.type.toSqlStringType()}"
            )
            if (fillValue != null) {
                connection().rawQuery("UPDATE $rekordType SET ${column.name} = ?", listOf(fillValue))
            }
            if (field.field.searchable) connection().createIndex(rekordType, column.name)
        }
        if (field.field.fullText) enableFullText(rekordType, column.name)
    }

    /**
     * Adds the column the words of the field are kept in, unless the table has it, and fills it
     * from the values the rekords stored hold - each row found by its rowid, which nothing in
     * between rebuilds the table to change.
     */
    override suspend fun enableFullText(rekordType: String, fieldName: String) {
        val wordsColumn = fullTextColumn(fieldName)
        if (connection().tableSchema(rekordType).none { it.name == wordsColumn }) {
            connection().rawQuery("ALTER TABLE $rekordType ADD COLUMN $wordsColumn ${SQLType.TextNullable.toSqlStringType()}")
        }
        val rows = connection().rawQuery("SELECT rowid AS $ROW_ID, $fieldName FROM $rekordType").toList()
        for (row in rows) {
            connection().rawQuery(
                "UPDATE $rekordType SET $wordsColumn = ? WHERE rowid = ?",
                listOf(row[fieldName]?.let { fullTextTerms(it.toString()) }, row[ROW_ID]),
            )
        }
    }

    override suspend fun removeField(rekordType: String, fieldName: String) {
        if (isCompositeListField(rekordType, fieldName)) {
            connection().rawQuery("DROP TABLE IF EXISTS ${rekordType}_${fieldName}")
        } else {
            // The words of a fullText field go with it - a table without them leaves this alone.
            recreateTable(rekordType, columnsToRemove = setOf(fieldName, fullTextColumn(fieldName)))
        }
    }

    /**
     * Adds the column of [newField] and fills it row by row, each found by its rowid - which
     * nothing in between rebuilds the table to change - before the column of [oldFieldName] goes.
     */
    override suspend fun convertField(
        rekordType: String,
        oldFieldName: String,
        newField: FieldWithType,
        convert: (PrimitiveRekordValue?) -> PrimitiveRekordValue?,
    ) {
        addField(rekordType, newField, defaultValue = null)
        val column = newField.toSqlColumn()
        val rows = connection().rawQuery("SELECT rowid AS $ROW_ID, $oldFieldName FROM $rekordType").toList()
        for (row in rows) {
            val value = convert(row[oldFieldName])
            require(if (value == null) column.type.isNullable else column.type.holds(value)) {
                "$value, made of ${row[oldFieldName]}, cannot be held by ${column.name} of $rekordType"
            }
            connection().rawQuery(
                "UPDATE $rekordType SET ${column.name} = ? WHERE rowid = ?",
                listOf(value, row[ROW_ID]),
            )
        }
        // The words were kept as the column was added, before it held what it holds now.
        if (newField.field.fullText) enableFullText(rekordType, column.name)
        removeField(rekordType, oldFieldName)
    }

    override suspend fun renameField(
        rekordType: String,
        oldFieldName: String,
        newFieldName: String,
    ) {
        if (isCompositeListField(rekordType, oldFieldName)) {
            connection().rawQuery(
                "ALTER TABLE ${rekordType}_${oldFieldName} RENAME TO ${rekordType}_${newFieldName}"
            )
        } else {
            recreateTable(
                rekordType,
                columnRenames = mapOf(
                    oldFieldName to newFieldName,
                    fullTextColumn(oldFieldName) to fullTextColumn(newFieldName),
                ),
            )
        }
    }

    private fun isCompositeListField(rekordType: String, fieldName: String): Boolean =
        rekordSchema(rekordType)[fieldName]?.type is RekordListKType

    private fun listFields(rekordType: String) =
        rekordSchema(rekordType).values.filter { it.type is RekordListKType }

    /**
     * Builds [tableName] again with its columns changed, and copies its rows over.
     *
     * @param columnsToAdd the columns to add, each with the value the rows copied are given.
     */
    private suspend fun recreateTable(
        tableName: String,
        columnsToRemove: Set<String> = emptySet(),
        columnRenames: Map<String, String> = emptyMap(),
        columnsToAdd: List<Pair<SQLColumn, PrimitiveRekordValue>> = emptyList(),
    ) {
        val originalColumns = connection().tableSchema(tableName).filter { it.name !in columnsToRemove }
        val renamedColumns = originalColumns.map { col ->
            columnRenames[col.name]?.let { newName -> SQLColumn(newName, col.isPrimaryKey, col.type) } ?: col
        } + columnsToAdd.map { (column, _) -> column }
        val tmpTable = "${tableName}_new"
        connection().rawQuery(buildCreateTableDDL(tmpTable, renamedColumns, ifNotExists = false))
        val oldCols = (originalColumns.map { it.name } + columnsToAdd.map { "?" }).joinToString(", ")
        val newCols = renamedColumns.joinToString(", ") { it.name }
        connection().rawQuery(
            "INSERT INTO $tmpTable ($newCols) SELECT $oldCols FROM $tableName",
            columnsToAdd.map { (_, value) -> value },
        )
        connection().rawQuery("DROP TABLE $tableName")
        connection().rawQuery("ALTER TABLE $tmpTable RENAME TO $tableName")
        // The table's indexes went with it. They are built again from the schema, the way
        // addRekordType builds them, for the searchable fields the new table has a column for: an
        // index follows a field renamed, goes with one removed and comes with one added. A
        // junction table, not being a rekord type, has none.
        val columnNames = renamedColumns.map { it.name }.toSet()
        rekordSchema(tableName).values
            .filter { it.field.searchable && it.field.name in columnNames }
            .forEach { connection().createIndex(tableName, it.field.name) }
    }

    private suspend fun ensureMetaTable() {
        connection().rawQuery(
            "CREATE TABLE IF NOT EXISTS $META_TABLE " +
                    "($KEY_COLUMN TEXT NOT NULL PRIMARY KEY, $VALUE_COLUMN TEXT NOT NULL)"
        )
    }

    companion object {
        private const val META_TABLE = "_meta"
        private const val KEY_COLUMN = "key"
        private const val VALUE_COLUMN = "value"
        private const val VERSION_KEY = "version"
        private const val GENERATED_ID_KEY_PREFIX = "generated_id:"
        private const val ROW_ID = "_rowid"
    }
}

/**
 * The columns the ids of a rekord with these fields are kept in, with their types: an id of its
 * own is a column, one holding a rekord a column for each id of that rekord, named after the field
 * and the id - as deep as they nest.
 */
private fun Collection<FieldWithType>.idColumns(): List<Pair<String, SQLType>> =
    filter { it.field.id }.flatMap { (field, ktype) ->
        when (ktype) {
            is RekordKType -> ktype.allFields().idColumns().map { (column, sqlType) -> "${field.name}_$column" to sqlType }
            is RekordListKType -> emptyList()
            else -> listOf(field.name to ktype.toSQLType())
        }
    }

private suspend fun SQLConnection.createTable(
    tableName: String,
    columns: List<SQLColumn>,
    indices: List<String> = emptyList(),
) {
    rawQuery(buildCreateTableDDL(tableName, columns, ifNotExists = true))
    indices.forEach { createIndex(tableName, it) }
}

private fun buildCreateTableDDL(
    tableName: String,
    columns: List<SQLColumn>,
    ifNotExists: Boolean,
): String = buildString {
    append("CREATE TABLE ")
    if (ifNotExists) append("IF NOT EXISTS ")
    append("$tableName (")
    columns.forEachIndexed { index, column ->
        if (index > 0) append(", ")
        append("${column.name} ${column.type.toSqlStringType()}")
    }
    val primaryKeys = columns.filter { it.isPrimaryKey }.map { it.name }
    if (primaryKeys.isNotEmpty()) {
        append(", PRIMARY KEY (${primaryKeys.joinToString(", ")})")
    }
    append(")")
}

private suspend fun SQLConnection.createIndex(tableName: String, columnName: String) {
    rawQuery("CREATE INDEX IF NOT EXISTS idx_${tableName}_${columnName} ON $tableName ($columnName)")
}