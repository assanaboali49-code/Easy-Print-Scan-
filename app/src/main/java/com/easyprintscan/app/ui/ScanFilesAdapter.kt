package com.easyprintscan.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.easyprintscan.app.R
import com.easyprintscan.app.util.NetworkUtils
import com.google.android.material.button.MaterialButton
import java.io.File

class ScanFilesAdapter(
    private val onPreview: (File) -> Unit,
    private val onQuickPrint: (File) -> Unit
) : RecyclerView.Adapter<ScanFilesAdapter.VH>() {

    private var items: List<File> = emptyList()

    fun submit(files: List<File>) {
        items = files
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_scan_file, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val file = items[position]
        holder.tvName.text = file.name
        holder.tvMeta.text = "${NetworkUtils.formatFileSize(file.length())}  •  ${NetworkUtils.formatDate(file.lastModified())}"
        holder.itemView.setOnClickListener { onPreview(file) }
        holder.btnQuickPrint.setOnClickListener { onQuickPrint(file) }
    }

    override fun getItemCount(): Int = items.size

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val tvName: TextView = v.findViewById(R.id.tvFileName)
        val tvMeta: TextView = v.findViewById(R.id.tvFileMeta)
        val btnQuickPrint: MaterialButton = v.findViewById(R.id.btnQuickPrint)
    }
}
