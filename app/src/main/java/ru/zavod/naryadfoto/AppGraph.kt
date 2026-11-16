package ru.zavod.naryadfoto

import android.content.Context
import ru.zavod.naryadfoto.data.AppDao
import ru.zavod.naryadfoto.data.AppDb
import ru.zavod.naryadfoto.data.PhotoRepo

/** Единая точка доступа к БД и хранилищу фото. */
class AppGraph(context: Context) {
    val dao: AppDao = AppDb.get(context.applicationContext).dao()
    val repo: PhotoRepo = PhotoRepo(context.applicationContext, dao)
    val ai: AiEngine = AiEngine(context.applicationContext)
}
