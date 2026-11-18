package ru.zavod.naryadfoto.data

import android.content.Context
import androidx.room.Database
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.Update
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

enum class PhotoKind { SHEET, RESULT }

@Entity(tableName = "zadaniya")
data class Zanie(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val description: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "naryady",
    foreignKeys = [
        ForeignKey(
            entity = Zanie::class,
            parentColumns = ["id"],
            childColumns = ["zanieId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [Index("zanieId")],
)
data class Naryad(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val zanieId: Long,
    val number: String,
    val name: String? = null,
    val note: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "photos",
    foreignKeys = [
        ForeignKey(
            entity = Naryad::class,
            parentColumns = ["id"],
            childColumns = ["naryadId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [Index("naryadId")],
)
data class Photo(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val naryadId: Long,
    val kind: PhotoKind,
    val label: String?,
    val fileName: String,
    val thumbName: String,
    val capturedAt: Long = System.currentTimeMillis(),
)

/**
 * Запрос к ИИ: пользователь может менять текст под конкретное задание.
 * kind определяет, где запрос предлагается (лист наряда / фото результата);
 * saved=1 — пользователь сохранил его как «готовый», остальные — история.
 */
@Entity(tableName = "ai_prompts")
data class AiPrompt(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val kind: PhotoKind,
    val text: String,
    val saved: Boolean = false,
    val useCount: Int = 0,
    val lastUsedAt: Long = System.currentTimeMillis(),
)

data class ZanieListItem(@Embedded val zanie: Zanie, val naryadCount: Int)

data class NaryadListItem(
    @Embedded val naryad: Naryad,
    val sheetCount: Int,
    val resultCount: Int,
)

class Converters {
    @TypeConverter
    fun kindToInt(kind: PhotoKind): Int = kind.ordinal

    @TypeConverter
    fun intToKind(value: Int): PhotoKind = PhotoKind.entries[value]
}

@Dao
interface AppDao {
    // Задания
    @Insert
    suspend fun insertZanie(zanie: Zanie): Long

    @Delete
    suspend fun deleteZanie(zanie: Zanie)

    @Query("SELECT * FROM zadaniya WHERE id = :id")
    suspend fun getZanie(id: Long): Zanie?

    @Query(
        """
        SELECT z.*,
               (SELECT COUNT(*) FROM naryady n WHERE n.zanieId = z.id) AS naryadCount
        FROM zadaniya z
        ORDER BY z.createdAt DESC
        """
    )
    fun flowZanieList(): Flow<List<ZanieListItem>>

    // Наряды
    @Insert
    suspend fun insertNaryad(naryad: Naryad): Long

    @Delete
    suspend fun deleteNaryad(naryad: Naryad)

    @Update
    suspend fun updateNaryad(naryad: Naryad)

    @Query("SELECT * FROM naryady WHERE id = :id")
    suspend fun getNaryad(id: Long): Naryad?

    @Query(
        """
        SELECT n.*,
               (SELECT COUNT(*) FROM photos p WHERE p.naryadId = n.id AND p.kind = 0) AS sheetCount,
               (SELECT COUNT(*) FROM photos p WHERE p.naryadId = n.id AND p.kind = 1) AS resultCount
        FROM naryady n
        WHERE n.zanieId = :zanieId
        ORDER BY n.createdAt DESC
        """
    )
    fun flowNaryadList(zanieId: Long): Flow<List<NaryadListItem>>

    @Query("SELECT id FROM naryady WHERE zanieId = :zanieId")
    suspend fun getNaryadIds(zanieId: Long): List<Long>

    // Фото
    @Insert
    suspend fun insertPhoto(photo: Photo): Long

    @Delete
    suspend fun deletePhoto(photo: Photo)

    @Update
    suspend fun updatePhoto(photo: Photo)

    @Query("SELECT * FROM photos WHERE naryadId = :naryadId ORDER BY kind ASC, capturedAt ASC")
    fun flowPhotos(naryadId: Long): Flow<List<Photo>>

    @Query("SELECT * FROM photos WHERE id = :id")
    suspend fun getPhoto(id: Long): Photo?

    // Запросы к ИИ: сохранённые «готовые» и история использованных
    @Insert
    suspend fun insertPrompt(prompt: AiPrompt): Long

    @Update
    suspend fun updatePrompt(prompt: AiPrompt)

    @Query("DELETE FROM ai_prompts WHERE id = :id")
    suspend fun deletePrompt(id: Long)

    @Query("SELECT * FROM ai_prompts WHERE kind = :kind AND text = :text LIMIT 1")
    suspend fun findPrompt(kind: PhotoKind, text: String): AiPrompt?

    @Query("SELECT * FROM ai_prompts WHERE kind = :kind AND saved = 1 ORDER BY lastUsedAt DESC")
    suspend fun savedPrompts(kind: PhotoKind): List<AiPrompt>

    @Query(
        """
        SELECT * FROM ai_prompts
        WHERE kind = :kind AND saved = 0 AND lastUsedAt > 0
        ORDER BY lastUsedAt DESC LIMIT 8
        """
    )
    suspend fun recentPrompts(kind: PhotoKind): List<AiPrompt>
}

@Database(
    entities = [Zanie::class, Naryad::class, Photo::class, AiPrompt::class],
    version = 3,
    exportSchema = false,
)
@TypeConverters(Converters::class)
abstract class AppDb : RoomDatabase() {
    abstract fun dao(): AppDao

    companion object {
        @Volatile
        private var instance: AppDb? = null

        // Версия 1: плоские наряды. Версия 2: задания → наряды.
        // Существующие наряды и их фото переносятся в служебное задание.
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `zadaniya` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL," +
                        "`title` TEXT NOT NULL," +
                        "`description` TEXT," +
                        "`createdAt` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "INSERT INTO `zadaniya` (`title`, `createdAt`) " +
                        "VALUES ('Перенесённые записи', CAST(strftime('%s','now') AS INTEGER) * 1000)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `naryady_new` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL," +
                        "`zanieId` INTEGER NOT NULL," +
                        "`number` TEXT NOT NULL," +
                        "`name` TEXT," +
                        "`note` TEXT," +
                        "`createdAt` INTEGER NOT NULL," +
                        "FOREIGN KEY(`zanieId`) REFERENCES `zadaniya`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                db.execSQL(
                    "INSERT INTO `naryady_new` (`id`, `zanieId`, `number`, `name`, `note`, `createdAt`) " +
                        "SELECT `id`, 1, `number`, `name`, `note`, `createdAt` FROM `naryady`"
                )
                db.execSQL("DROP TABLE `naryady`")
                db.execSQL("ALTER TABLE `naryady_new` RENAME TO `naryady`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_naryady_zanieId` ON `naryady` (`zanieId`)")
            }
        }

        // Версия 3: таблица запросов к ИИ; фото и наряды не трогаем.
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `ai_prompts` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL," +
                        "`kind` INTEGER NOT NULL," +
                        "`text` TEXT NOT NULL," +
                        "`saved` INTEGER NOT NULL," +
                        "`useCount` INTEGER NOT NULL," +
                        "`lastUsedAt` INTEGER NOT NULL)"
                )
            }
        }

        fun get(context: Context): AppDb =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(context, AppDb::class.java, "naryad.db")
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
    }
}
