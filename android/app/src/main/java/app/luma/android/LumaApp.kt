package app.luma.android

import android.app.Application

/** Application：创建并持有手工依赖图 AppGraph（契约 §2）。 */
class LumaApp : Application() {

    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
    }
}
