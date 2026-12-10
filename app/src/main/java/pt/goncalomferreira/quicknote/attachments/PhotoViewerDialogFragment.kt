package pt.goncalomferreira.quicknote.attachments

import android.app.Dialog
import android.content.DialogInterface
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import pt.goncalomferreira.quicknote.NoteEditActivity
import pt.goncalomferreira.quicknote.R

internal class PhotoViewerDialogFragment : DialogFragment() {
    private var content: PhotoViewerContent? = null
    private var unobserveAccount: (() -> Unit)? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        Dialog(requireContext(), R.style.Theme_QuickNote)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.dialog_photo_viewer, container, false).also { root ->
            ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
                val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                insets
            }
        }

    override fun onStart() {
        super.onStart()
        val host = activity as? NoteEditActivity
        val viewer = host?.photoViewerForDialog
        if (host == null || viewer == null) {
            dismissAllowingStateLoss()
            return
        }
        configureWindow()
        if (content == null) {
            val binding = PhotoViewerContent(requireView(), viewer) { dismiss() }
            content = binding
            viewLifecycleOwner.lifecycleScope.launch {
                viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    combine(viewer.state, host.photoViewerAttachmentState) { _, _ -> Unit }.collect {
                        binding.render()
                    }
                }
            }
        }
        unobserveAccount = host.observePhotoViewerAccess { content?.render() }
        content?.render()
        ViewCompat.requestApplyInsets(requireView())
    }

    override fun onStop() {
        unobserveAccount?.invoke()
        unobserveAccount = null
        content?.clearImage()
        super.onStop()
    }

    override fun onDismiss(dialog: DialogInterface) {
        // DialogFragment also calls onDismiss when it destroys the dialog window on rotation.
        if (content != null && activity?.isChangingConfigurations != true) {
            (activity as? NoteEditActivity)?.closePhotoViewer()
        }
        super.onDismiss(dialog)
    }

    override fun onDestroyView() {
        content?.release()
        content = null
        super.onDestroyView()
    }

    @Suppress("DEPRECATION")
    private fun configureWindow() {
        val window = dialog?.window ?: return
        window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        window.decorView.setBackgroundColor(Color.BLACK)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    companion object {
        const val TAG = "photo-viewer"
    }
}

internal class PhotoViewerContent(
    private val root: View,
    private val viewer: PhotoViewerViewModel,
    close: () -> Unit
) {
    private val pager = root.findViewById<ViewPager2>(R.id.photoViewerPager)
    private val previous = root.findViewById<View>(R.id.photoViewerPrevious)
    private val next = root.findViewById<View>(R.id.photoViewerNext)
    private val counter = root.findViewById<TextView>(R.id.photoViewerCounter)
    private val progress = root.findViewById<View>(R.id.photoViewerProgress)
    private val error = root.findViewById<View>(R.id.photoViewerError)
    private val errorText = root.findViewById<TextView>(R.id.photoViewerErrorText)
    private val retry = root.findViewById<View>(R.id.photoViewerRetry)
    private var syncing = false
    private var selectedKey: String? = null
    private val pages = PhotoViewerPages { allowed -> pager.isUserInputEnabled = allowed }
    private val pageChanges = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageSelected(position: Int) {
            if (syncing || pager.currentItem != position) return
            pages.keys.getOrNull(position)?.let(viewer::select)
        }
    }

    init {
        pager.adapter = pages
        pager.registerOnPageChangeCallback(pageChanges)
        root.findViewById<View>(R.id.photoViewerClose).setOnClickListener { close() }
        previous.setOnClickListener { viewer.previous() }
        next.setOnClickListener { viewer.next() }
        retry.setOnClickListener { viewer.retry() }
    }

    fun render() {
        viewer.validateSession()
        val candidate = viewer.state.value.currentKey
        val bitmap = candidate?.let(viewer::bitmapFor)
        val state = viewer.state.value
        val key = state.currentKey
        if (selectedKey != key) {
            pages.show(null, null)
            selectedKey = key
            pager.isUserInputEnabled = true
        }

        syncing = true
        try {
            pages.setKeys(state.photoKeys)
            if (state.index >= 0 && pager.currentItem != state.index) {
                pager.setCurrentItem(state.index, false)
            }
        } finally {
            syncing = false
        }
        pages.show(key, bitmap.takeIf { candidate == key })

        counter.isVisible = key != null
        if (key != null) {
            counter.text = root.context.getString(R.string.photo_viewer_counter, state.index + 1, state.total)
            counter.contentDescription = root.context.getString(R.string.photo_viewer_position, state.index + 1, state.total)
        }
        setNavigation(previous, state.hasPrevious, state.total)
        setNavigation(next, state.hasNext, state.total)
        progress.isVisible = state.status == PhotoViewerStatus.Loading
        val failure = when (val status = state.status) {
            is PhotoViewerStatus.Failed -> status.error
            PhotoViewerStatus.Closed -> PhotoViewerError.SESSION_UNAVAILABLE
            else -> null
        }
        error.isVisible = failure != null
        if (failure != null) errorText.setText(errorMessage(failure))
        retry.isVisible = failure != null && key != null && failure != PhotoViewerError.AUTHENTICATION
    }

    fun clearImage() {
        pages.show(null, null)
        pager.isUserInputEnabled = true
    }

    fun release() {
        clearImage()
        pager.unregisterOnPageChangeCallback(pageChanges)
        pager.adapter = null
    }

    private fun setNavigation(button: View, available: Boolean, total: Int) {
        button.isVisible = total > 1
        button.isEnabled = available
        button.alpha = if (available) 0.75f else 0.3f
    }

    private fun errorMessage(problem: PhotoViewerError): Int = when (problem) {
        PhotoViewerError.SESSION_UNAVAILABLE -> R.string.photo_viewer_session_error
        PhotoViewerError.MISSING_PHOTO -> R.string.photo_viewer_missing_error
        PhotoViewerError.INVALID_IMAGE -> R.string.photo_viewer_invalid_error
        PhotoViewerError.AUTHENTICATION -> R.string.photo_viewer_auth_error
        PhotoViewerError.DOWNLOAD_FAILED -> R.string.photo_viewer_download_error
    }
}

private class PhotoViewerPages(private val onPagingAllowed: (Boolean) -> Unit) :
    RecyclerView.Adapter<PhotoViewerPages.Page>() {
    var keys: List<String> = emptyList()
        private set
    private val attached = mutableSetOf<Page>()
    private var selectedKey: String? = null
    private var bitmap: Bitmap? = null

    class Page(val image: ZoomableImageView) : RecyclerView.ViewHolder(image) {
        var key: String? = null
    }

    fun setKeys(newKeys: List<String>) {
        if (keys == newKeys) return
        keys = newKeys
        notifyDataSetChanged()
    }

    fun show(key: String?, image: Bitmap?) {
        if (selectedKey == key && bitmap === image) return
        selectedKey = key
        bitmap = image
        attached.forEach(::showOn)
    }

    override fun getItemCount(): Int = keys.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Page =
        Page(ZoomableImageView(parent.context).apply {
            layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }).also { page ->
            page.image.onPagingAllowedChanged = { allowed ->
                if (page in attached && page.key == selectedKey && bitmap != null) onPagingAllowed(allowed)
            }
        }

    override fun onBindViewHolder(holder: Page, position: Int) {
        holder.image.showPhoto(null)
        holder.key = keys[position]
        holder.image.contentDescription =
            holder.image.context.getString(R.string.photo_viewer_position, position + 1, keys.size)
        if (holder in attached) showOn(holder)
    }

    override fun onViewAttachedToWindow(holder: Page) {
        attached += holder
        showOn(holder)
    }

    override fun onViewDetachedFromWindow(holder: Page) {
        attached -= holder
        holder.image.showPhoto(null)
    }

    override fun onViewRecycled(holder: Page) {
        attached -= holder
        holder.key = null
        holder.image.showPhoto(null)
    }

    private fun showOn(holder: Page) {
        holder.image.showPhoto(bitmap.takeIf { holder.key == selectedKey })
    }
}
