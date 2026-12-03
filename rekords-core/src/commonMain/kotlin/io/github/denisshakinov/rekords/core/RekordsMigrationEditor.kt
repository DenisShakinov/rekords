@file:OptIn(InternalRekordsApi::class)

package io.github.denisshakinov.rekords.core

import kotlin.coroutines.RestrictsSuspension
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/**
 * The editor a schema is created and upgraded on, in [RekordsSchema.onCreate] and
 * [RekordsSchema.onUpgrade]: the rekords operations of a [RekordsEditor], together with the
 * changes to the storage the rekords are kept in.
 *
 * A migration runs in a transaction of its own, so a failing one leaves the storage the way it
 * was, at the version it was. See [RekordsSchemaEditor] for what each change does.
 */
@RestrictsSuspension
interface RekordsMigrationEditor : RekordsEditor {

    /** See [RekordsSchemaEditor.addRekordType]. */
    suspend fun addRekordType(rekordClass: KClass<*>)

    /** See [RekordsSchemaEditor.removeRekordType]. */
    suspend fun removeRekordType(rekordType: String)

    /** See [RekordsSchemaEditor.renameRekordType]. */
    suspend fun renameRekordType(oldRekordType: String, newRekordType: String)

    /** See [RekordsSchemaEditor.addField]. */
    suspend fun addField(
        rekordType: String,
        field: FieldWithType,
        defaultValue: PrimitiveRekordValue? = null,
    )

    /** See [RekordsSchemaEditor.removeField]. */
    suspend fun removeField(rekordType: String, fieldName: String)

    /** See [RekordsSchemaEditor.renameField]. */
    suspend fun renameField(rekordType: String, oldFieldName: String, newFieldName: String)

    /**
     * Gives every rekord of [rekordType] [newField] - a field of a primitive type, neither encrypted
     * nor holding a rekord, that the rekords stored do not hold yet - holding what [convert] makes
     * of the value they hold in [oldFieldName], and then removes [oldFieldName]: a field that
     * changes its type, say, under a new name. Its value is read the way a field of [oldType] is -
     * a field the schema may no longer have, and that was not encrypted - and [convert] is handed
     * null for a rekord holding none.
     *
     * To keep the name of the field, convert it under another one and rename that back.
     *
     * @throws IllegalArgumentException when [convert] gives a value [newField] cannot hold, or
     * [newField] is no field to convert into.
     */
    suspend fun convertField(
        rekordType: String,
        oldFieldName: String,
        oldType: KType,
        newField: FieldWithType,
        convert: (PrimitiveRekordValue?) -> PrimitiveRekordValue?,
    )

    /**
     * See [RekordsSchemaEditor.enableFullText].
     *
     * @throws IllegalArgumentException when the schema does not mark the field fullText.
     */
    suspend fun enableFullText(rekordType: String, fieldName: String)
}

suspend inline fun <reified R> RekordsMigrationEditor.addRekordType() =
    addRekordType(R::class)

suspend inline fun <reified R> RekordsMigrationEditor.removeRekordType() =
    removeRekordType(rekordType<R>())

suspend inline fun <reified R> RekordsMigrationEditor.renameRekordType(oldRekordType: String) =
    renameRekordType(oldRekordType, rekordType<R>())

suspend inline fun <reified R> RekordsMigrationEditor.addField(
    fieldName: String,
    defaultValue: PrimitiveRekordValue? = null,
) = addField(rekordType<R>(), allFields<R>().first { it.field.name == fieldName }, defaultValue)

suspend inline fun <reified R> RekordsMigrationEditor.removeField(fieldName: String) =
    removeField(rekordType<R>(), fieldName)

suspend inline fun <reified R> RekordsMigrationEditor.renameField(
    oldFieldName: String,
    newFieldName: String
) = renameField(rekordType<R>(), oldFieldName, newFieldName)

/**
 * See [RekordsMigrationEditor.convertField]: [newFieldName] of [R] holding what [convert] makes of
 * the value of [oldFieldName], a field of [T] - which [convert] is handed as one, or null for none.
 */
suspend inline fun <reified R, reified T> RekordsMigrationEditor.convertField(
    oldFieldName: String,
    newFieldName: String,
    noinline convert: (T?) -> PrimitiveRekordValue?,
) = convertField(
    rekordType = rekordType<R>(),
    oldFieldName = oldFieldName,
    oldType = typeOf<T>(),
    newField = allFields<R>().first { it.field.name == newFieldName },
    convert = { value -> convert(value as T?) },
)

suspend inline fun <reified R> RekordsMigrationEditor.enableFullText(fieldName: String) =
    enableFullText(rekordType<R>(), fieldName)

/**
 * The migration editor over [editor], the one a transaction runs on: the changes to the storage go
 * to its schema editor, and everything else to it.
 */
internal class SchemaMigrationEditor(
    private val editor: RekordsEditor,
) : RekordsMigrationEditor, RekordsEditor by editor {

    override suspend fun addRekordType(rekordClass: KClass<*>) =
        editor.schemaEditor.addRekordType(rekordClass)

    /** The numbers its generated ids were given go with it: a type added under its name starts anew. */
    override suspend fun removeRekordType(rekordType: String) {
        editor.schemaEditor.removeRekordType(rekordType)
        if (editor.schemaEditor.largestGeneratedId(rekordType) != 0L) {
            editor.schemaEditor.updateLargestGeneratedId(rekordType, 0L)
        }
    }

    /** The numbers its generated ids were given are kept under [newRekordType], for none to be given again. */
    override suspend fun renameRekordType(oldRekordType: String, newRekordType: String) {
        editor.schemaEditor.renameRekordType(oldRekordType, newRekordType)
        val largest: Long = editor.schemaEditor.largestGeneratedId(oldRekordType)
        if (largest != 0L) {
            editor.schemaEditor.updateLargestGeneratedId(newRekordType, largest)
            editor.schemaEditor.updateLargestGeneratedId(oldRekordType, 0L)
        }
    }

    override suspend fun addField(
        rekordType: String,
        field: FieldWithType,
        defaultValue: PrimitiveRekordValue?,
    ) = editor.schemaEditor.addField(rekordType, field, editor.storedDefaultValue(field, defaultValue))

    override suspend fun removeField(rekordType: String, fieldName: String) =
        editor.schemaEditor.removeField(rekordType, fieldName)

    override suspend fun renameField(rekordType: String, oldFieldName: String, newFieldName: String) =
        editor.schemaEditor.renameField(rekordType, oldFieldName, newFieldName)

    override suspend fun convertField(
        rekordType: String,
        oldFieldName: String,
        oldType: KType,
        newField: FieldWithType,
        convert: (PrimitiveRekordValue?) -> PrimitiveRekordValue?,
    ) {
        val newType: KType = newField.type
        require(newType !is EncryptedKType && newType !is RekordKType && newType !is RekordListKType) {
            "${newField.field.name} of $rekordType holds no plain primitive value to convert into"
        }
        require(oldFieldName != newField.field.name) {
            "$oldFieldName of $rekordType is converted under a new name, to be renamed back after"
        }
        editor.schemaEditor.convertField(rekordType, oldFieldName, newField) { stored ->
            convert(stored?.storedAs(oldType)).toStoredValue()
        }
    }

    override suspend fun enableFullText(rekordType: String, fieldName: String) {
        require(editor.schemaEditor.rekordSchema(rekordType)[fieldName]?.field?.fullText == true) {
            "$fieldName of $rekordType is not fullText in the schema: mark it @Field(fullText = true)."
        }
        editor.schemaEditor.enableFullText(rekordType, fieldName)
    }

    /** Joins the transaction the migration runs in, as the store's editors do. */
    override suspend fun <T> transaction(action: suspend RekordsEditor.() -> T): T =
        runOnEditor(this, action)
}
