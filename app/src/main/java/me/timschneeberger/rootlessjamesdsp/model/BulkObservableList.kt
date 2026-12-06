package me.timschneeberger.rootlessjamesdsp.model

import androidx.databinding.ObservableArrayList
import androidx.databinding.ObservableList

/**
 * An observable list that can swap its whole content in one step.
 *
 * clear() followed by addAll() reaches every listener twice, and the first
 * time the list is empty. The EQ screens save on every change, so a load used
 * to write (and broadcast) an empty curve before the real one. replaceWith()
 * changes the content without telling anyone and then calls onChanged once.
 */
open class BulkObservableList<T> : ObservableArrayList<T>() {
    private val observers = ArrayList<ObservableList.OnListChangedCallback<*>>()

    override fun addOnListChangedCallback(callback: ObservableList.OnListChangedCallback<*>?) {
        if (callback != null && callback !in observers) observers.add(callback)
        super.addOnListChangedCallback(callback)
    }

    override fun removeOnListChangedCallback(callback: ObservableList.OnListChangedCallback<*>?) {
        observers.remove(callback)
        super.removeOnListChangedCallback(callback)
    }

    @Suppress("UNCHECKED_CAST")
    fun replaceWith(items: Collection<T>) {
        if (isEmpty() && items.isEmpty()) return
        val current = observers.toList()
        for (o in current) super.removeOnListChangedCallback(o)
        try {
            clear()
            addAll(items)
        } finally {
            for (o in current) super.addOnListChangedCallback(o)
        }
        for (o in current)
            (o as ObservableList.OnListChangedCallback<ObservableList<T>>).onChanged(this)
    }
}
