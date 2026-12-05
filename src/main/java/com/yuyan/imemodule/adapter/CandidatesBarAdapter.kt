package com.yuyan.imemodule.adapter

import android.content.Context
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.emoji2.widget.EmojiTextView
import androidx.recyclerview.widget.RecyclerView
import com.yuyan.imemodule.R
import com.yuyan.imemodule.callback.OnRecyclerItemClickListener
import com.yuyan.imemodule.data.theme.ThemeManager.activeTheme
import com.yuyan.imemodule.service.DecodingInfo
import com.yuyan.imemodule.singleton.EnvironmentSingleton.Companion.instance

/**
 * 候选词界面适配器
 */
class CandidatesBarAdapter(context: Context?) :
    RecyclerView.Adapter<CandidatesBarAdapter.SymbolHolder>() {
    private val inflater: LayoutInflater
    private var mOnItemClickListener: OnRecyclerItemClickListener? = null
    private var mOnItemLongClickListener: OnRecyclerItemClickListener? = null
    private var mActiveCandNo:Int = 0
    fun setOnItemClickLitener(mOnItemClickLitener: OnRecyclerItemClickListener?) {
        mOnItemClickListener = mOnItemClickLitener
    }
    /** 长按候选（「忘记该词」入口） */
    fun setOnItemLongClickLitener(l: OnRecyclerItemClickListener?) {
        mOnItemLongClickListener = l
    }

    init {
        mActiveCandNo = 0
        inflater = LayoutInflater.from(context)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SymbolHolder {
        val view = inflater.inflate(R.layout.sdk_item_recyclerview_candidates_bar, parent, false)
        return SymbolHolder(view)
    }

    override fun onBindViewHolder(holder: SymbolHolder, position: Int) {
        if(DecodingInfo.isCandidatesEmpty) return
        val cand = DecodingInfo.candidates[position]
        // 候选词的注释（万象的辅助码/读音、造词标记 *）跟在词后面显示，字号小一点。
        // 之前只渲染 text，把 comment 整个丢了 —— 开关调成辅助/读音开也看不到东西。
        // 隐藏注释走「内置方案补丁」（BuiltinComment），这里只负责渲染。
        if (cand.comment.isEmpty()) {
            holder.textView.text = cand.text
        } else {
            val s = android.text.SpannableString("${cand.text} ${cand.comment}")
            s.setSpan(
                android.text.style.RelativeSizeSpan(0.7f),
                cand.text.length, s.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            holder.textView.text = s
        }
        holder.textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, instance.candidateTextSize)
        holder.textView.setTextColor(if(mActiveCandNo-1 == position) activeTheme.accentKeyBackgroundColor else activeTheme.keyTextColor)
        if (mOnItemClickListener != null) {
            holder.textView.setOnClickListener { view: View? ->
                mOnItemClickListener!!.onItemClick(this@CandidatesBarAdapter, view, position)
            }
        }
        if (mOnItemLongClickListener != null) {
            // 长按 = 「忘记该词」入口（借鉴同文：长按候选弹菜单）。返回 true 表示已消费，
            // 否则会继续冒泡、被当成普通触摸。
            holder.textView.setOnLongClickListener { view: View? ->
                mOnItemLongClickListener!!.onItemClick(this@CandidatesBarAdapter, view, position)
                true
            }
        }
    }

    override fun getItemCount(): Int {
        return DecodingInfo.candidateSize
    }

    fun activeCandidates(activeCandNo:Int) {
        mActiveCandNo = activeCandNo
    }

    fun notifyChanged() {
        notifyDataSetChanged()
    }

    inner class SymbolHolder(view: View) : RecyclerView.ViewHolder(view) {
        var textView: EmojiTextView = view.findViewById(R.id.gv_candidates_bar_item)
        init {
            textView.setTextColor(activeTheme.keyTextColor)
        }
    }
}
