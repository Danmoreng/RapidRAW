package rapidraw.compose

internal enum class BatchPhotoEdit(val label: String, val rawOnly: Boolean = false) {
    Straighten("Auto straighten"),
    EnableLens("Enable lens corrections", rawOnly = true),
    DisableLens("Disable lens corrections", rawOnly = true),
    BlackWhite("Convert to black & white"),
    Color("Restore color"),
}

internal fun prepareBatchPhotoEdit(action: BatchPhotoEdit, photo: Photo, before: Edit): (Edit) -> Edit? {
    if (action.rawOnly && photo.format != PhotoFormat.Raw) return { null }
    return when (action) {
        BatchPhotoEdit.BlackWhite, BatchPhotoEdit.Color -> { current ->
            current.copy(monochrome = current.monochrome.copy(enabled = action == BatchPhotoEdit.BlackWhite))
        }
        BatchPhotoEdit.DisableLens -> { current -> current.copy(lensCorrections = 0) }
        BatchPhotoEdit.EnableLens -> {
            val available = withBatchImage(photo, lensCa = false) { (it as DevelopedRaw).lens.available }
            val update: (Edit) -> Edit? = { current ->
                if (available == 0) null else current.copy(lensCorrections = available)
            }
            update
        }
        BatchPhotoEdit.Straighten -> {
            val draft = before.cropDraft()
            val straightened = withBatchImage(photo, before.usesLensCa) { autoStraightenedDraft(draft, it, before) }
            val update: (Edit) -> Edit? = { current ->
                straightened?.takeIf {
                    current.cropDraft() == draft && current.lensCorrections == before.lensCorrections &&
                        current.lensDistortionAdjustment == before.lensDistortionAdjustment
                }?.applyTo(current)
            }
            update
        }
    }
}

private fun <T> withBatchImage(photo: Photo, lensCa: Boolean, use: (PreviewImage) -> T): T {
    if (photo.format != PhotoFormat.Raw) return use(loadPreview(photo.path))
    return RawRequest().use { request ->
        val generation = 1L
        request.update(generation)
        val image = request.load(ImageSourceStamp.read(photo.path), generation, lensCa)
        try {
            use(image)
        } finally {
            image.dispose()
        }
    }
}

internal fun Edit.cropDraft() = CropDraft(crop, angle, quarterTurns, cropAspect, perspective)

internal fun autoStraightenedDraft(draft: CropDraft, image: PreviewImage, edit: Edit): CropDraft? =
    straightenAngle(image, draft.turns, edit, draft.perspective)?.let { leveledDraft(draft, image, it) }

internal fun leveledDraft(draft: CropDraft, image: PreviewImage, angle: Float): CropDraft {
    val crop = if (draft.perspective.isEmpty()) {
        draft.crop.insideStraightenedPhoto(angle, image.sourceWidth.toFloat() / image.sourceHeight)
    } else {
        val bounds = guidedPerspectiveCrop(draft.perspective, image.sourceWidth, image.sourceHeight, angle)
        val bounded = bounds?.let(draft.crop::fitInside)
        check(bounded != null && bounded.width >= .012f && bounded.height >= .012f) {
            "No usable crop for this angle and perspective correction."
        }
        bounded
    }
    return draft.copy(crop = crop, angle = angle)
}
