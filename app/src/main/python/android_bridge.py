"""Camera adapter. The omr package is shared verbatim with the desktop engine."""
import json
import time
import zipfile
from pathlib import Path
import cv2
import numpy as np
from omr.errors import OMRError
from omr.marker_detection import detect_markers, select_corner_markers
from omr.quality import assess_quality
from omr.pipeline import process_exam_sheet
from omr.grading import AnswerKeyStore, PROFILES, grade_with_store, numeric
from omr.visualization import answer_needs_review, short_answer_columns, short_answer_symbols
from camera_tracker import SheetTracker

TEMPLATE = str(Path(__file__).parent / 'templates/real_sheet_experimental.json')
SHEET_TEMPLATES = {
    'current': TEMPLATE,
    'cv1239': str(Path(__file__).parent / 'templates/thpt_cv1239_4digit.json'),
}

def dumps(value):
    return json.dumps(value, ensure_ascii=False, allow_nan=False)

def camera_image(data, width, height, rotation):
    """Packed Y plane from CameraX, rotated clockwise into display orientation."""
    gray = np.frombuffer(data, np.uint8).reshape(height, width)
    if rotation not in (0, 90, 180, 270):
        raise ValueError('Invalid camera rotation')
    # Own the pixels even for rotation=0: CameraX/Java may reuse its buffer.
    return np.rot90(gray, -(rotation // 90)).copy(order='C')

class Scanner:
    AUTO_CAPTURE_DELAY_NS = 350_000_000
    MIN_STABLE_FRAMES = 2
    MAX_STEP_DRIFT = .045
    MAX_WINDOW_DRIFT = .12
    MAX_MISSED_FRAMES = 2
    MAX_CAPTURE_GAP_NS = 1_000_000_000
    GYRO_STEADY_THRESHOLD = .75
    GYRO_FORCE_TIMEOUT_NS = 1_200_000_000
    MAX_CANDIDATE_FRAMES = 6
    MAX_OMR_CANDIDATES = 3
    RETRYABLE_FAILURE_CODES = frozenset({
        'image_too_blurry',
        'marker_detection_failed',
        'alignment_failed',
        'orientation_failed',
    })

    def __init__(self, directory, template_path=TEMPLATE):
        self.directory = Path(directory)
        self.directory.mkdir(parents=True, exist_ok=True)
        self.template_path = template_path
        self.reset()

    def reset(self, preserve_diagnostic=False):
        self.done = False
        self.last_frame = None
        self.last_report = None
        self.last_preview_report = None
        self.captured_frame = None
        self.captured_report = None
        self.candidate_frames = []
        self.capture_info = {}
        self.cancel_pending_capture()
        if not preserve_diagnostic:
            self.failure_frame = None
            self.failure_report = None
            self.failure_metrics = None
        self.tracker = SheetTracker()

    def continue_scanning(self):
        """Resume live scanning after a transient capture failure while preserving diagnostics."""
        self.done = False
        self.captured_frame = None
        self.captured_report = None
        self.candidate_frames = []
        self.capture_info = {}
        self.cancel_pending_capture()
        self.tracker.reset()

    def set_template(self, template_id):
        if template_id not in SHEET_TEMPLATES:
            raise ValueError('Mẫu phiếu không hợp lệ.')
        from omr.template_loader import load_template
        path = SHEET_TEMPLATES[template_id]
        load_template(path)
        self.template_path = path
        self.reset()
        return template_id

    def cancel_pending_capture(self):
        self.pending_since_ns = None
        self.pending_corners = None
        self.last_corners = None
        self.pending_last_ns = None
        self.pending_misses = 0
        self.stable_count = 0
        self.candidate_buffer = []
        self._frame_seq = 0
        self._pending_capture_trigger = None

    def _automatic_capture_ready(self, report, timestamp_ns, gyro_motion=0.0):
        now = timestamp_ns if timestamp_ns is not None else time.monotonic_ns()
        if self.pending_last_ns is not None and (
                now <= self.pending_last_ns or now - self.pending_last_ns > self.MAX_CAPTURE_GAP_NS):
            self.cancel_pending_capture()

        if not report.get('capture_ready') or report.get('corners') is None:
            if self.pending_since_ns is not None:
                self.pending_misses += 1
                elapsed = max(0, now - self.pending_since_ns)
                if (self.pending_misses == 1 and elapsed >= self.AUTO_CAPTURE_DELAY_NS
                        and self.stable_count >= self.MIN_STABLE_FRAMES and self.candidate_buffer):
                    # We already collected crisp stable frames across the window; finalize from the buffer
                    # instead of delaying because the final frame had a brief shake/flicker.
                    report['capture_ready'] = True
                    report['capture_wait_ms'] = 0
                    report['stable_count'] = self.stable_count
                    return True
                if self.pending_misses > self.MAX_MISSED_FRAMES:
                    self.cancel_pending_capture()
                else:
                    report['capture_ready'] = False
                    report['capture_wait_ms'] = max(0, (self.AUTO_CAPTURE_DELAY_NS - elapsed + 999_999) // 1_000_000)
                    if report.get('state') == 'searching':
                        report.update(state='stabilizing', message='Đã thấy phiếu — giữ nhẹ máy…')
                    return False
            return False

        corners = np.asarray(report['corners'], dtype=np.float32)
        if self.pending_since_ns is None or self.pending_corners.shape != corners.shape:
            self.pending_since_ns = now
            self.pending_corners = corners.copy()
            self.last_corners = corners.copy()
            self.pending_misses = 0
            self.stable_count = 1
        else:
            step_drift = float(np.max(np.linalg.norm(corners - self.last_corners, axis=1)))
            window_drift = float(np.max(np.linalg.norm(corners - self.pending_corners, axis=1)))
            if step_drift > self.MAX_STEP_DRIFT * 1.8:
                # Large sudden motion: start a fresh window without hanging on stale corners.
                self.pending_since_ns = now
                self.pending_corners = corners.copy()
                self.candidate_buffer = []
                self.stable_count = 1
                self.pending_misses = 0
            elif step_drift > self.MAX_STEP_DRIFT or window_drift > self.MAX_WINDOW_DRIFT:
                # Moderate handheld drift: slide the window forward instead of resetting to zero.
                self.pending_corners = corners.copy()
                self.pending_since_ns = max(self.pending_since_ns, now - self.AUTO_CAPTURE_DELAY_NS // 2)
                self.stable_count = max(1, self.stable_count)
                self.pending_misses = 0
            else:
                self.pending_misses = 0
                self.stable_count += 1
            self.last_corners = corners.copy()
        self.pending_last_ns = now

        elapsed = max(0, now - self.pending_since_ns)
        if float(gyro_motion) > self.GYRO_STEADY_THRESHOLD and elapsed < self.GYRO_FORCE_TIMEOUT_NS:
            report['capture_ready'] = False
            report['capture_wait_ms'] = max(1, (self.AUTO_CAPTURE_DELAY_NS - elapsed + 999_999) // 1_000_000)
            report.update(state='stabilizing', message='Tay đang hơi rung — chờ nhịp ổn định…')
            return False

        ready = elapsed >= self.AUTO_CAPTURE_DELAY_NS and self.stable_count >= self.MIN_STABLE_FRAMES
        remaining = max(0, self.AUTO_CAPTURE_DELAY_NS - elapsed)
        report['capture_ready'] = ready
        report['capture_wait_ms'] = (remaining + 999_999) // 1_000_000
        report['stable_count'] = self.stable_count
        if not ready:
            report.update(state='stabilizing', message='Đã thấy phiếu — giữ nhẹ máy…')
        return ready

    def _record_candidate(self, gray, report, gyro_motion=0.0):
        # Measure sharpness on a fast half-res central crop when full-res is available.
        sharpness = SheetTracker._sheet_sharpness(gray[::2, ::2]) if gray.shape[1] > 1000 else float(report.get('sharpness') or 0.0)
        if sharpness <= 0.0:
            sharpness = SheetTracker._sheet_sharpness(gray)
        source_bonus = 1.25 if report.get('metrics', {}).get('capture_source') == 'markers' else 1.0
        motion_penalty = 1.0 + 2.0 * max(0.0, float(gyro_motion))
        quality_score = (max(sharpness, 1.0) * source_bonus) / motion_penalty
        self._frame_seq += 1
        entry = (quality_score, sharpness, self._frame_seq, gray, dict(report))
        self.candidate_buffer.append(entry)
        if len(self.candidate_buffer) > self.MAX_CANDIDATE_FRAMES:
            # Retain top-2 sharpest in this window plus most recent frames.
            by_score = sorted(self.candidate_buffer, key=lambda item: (item[0], item[2]), reverse=True)
            recent = self.candidate_buffer[-(self.MAX_CANDIDATE_FRAMES - 2):]
            merged = {item[2]: item for item in by_score[:2]}
            for item in recent:
                merged[item[2]] = item
            self.candidate_buffer = [merged[k] for k in sorted(merged)][:self.MAX_CANDIDATE_FRAMES]

    def _finalize_capture(self, report, began, capture_timestamp_ns, manual):
        if self.candidate_buffer:
            ranked = sorted(self.candidate_buffer, key=lambda item: (item[0], item[2]), reverse=True)
            best_score, best_sharpness, _, best_frame, _ = ranked[0]
            self.candidate_frames = [item[3] for item in ranked[:self.MAX_OMR_CANDIDATES]]
            for frame in self.candidate_frames:
                frame.setflags(write=False)
            self.captured_frame = best_frame
        else:
            if self.last_frame is None:
                return False
            best_sharpness = float(report.get('sharpness') or 0.0)
            self.last_frame.setflags(write=False)
            self.captured_frame = self.last_frame
            self.candidate_frames = [self.last_frame]

        frozen_ms = (time.perf_counter() - began) * 1000
        h, w = self.captured_frame.shape
        self.capture_info = {
            'source': 'retained_camera_y',
            'width': w,
            'height': h,
            'timestamp_ns': capture_timestamp_ns,
            'detection_to_retained_ms': round(frozen_ms, 2),
            'trigger': 'manual' if manual else 'automatic',
            'candidates_buffered': len(self.candidate_frames),
            'best_sharpness': round(best_sharpness, 2),
        }
        preview = cv2.resize(self.captured_frame, (min(w, 720), round(h * min(w, 720) / w)))
        path = self.directory / 'capture_preview.jpg'
        ok, encoded = cv2.imencode('.jpg', preview, [cv2.IMWRITE_JPEG_QUALITY, 90])
        if not ok:
            raise RuntimeError('Không tạo được ảnh xem trước.')
        path.write_bytes(encoded.tobytes())
        self.capture_info['ready_for_ui_ms'] = round((time.perf_counter() - began) * 1000, 2)
        report.update(state='captured', preview_path=str(path), capture=self.capture_info,
                      message='Đã giữ ảnh nét nhất — đang đọc phiếu…')
        self.captured_report = report
        (self.directory / 'capture-latency.json').write_text(dumps(self.capture_info), encoding='utf-8')
        return True

    def observe_preview(self, data, width, height, rotation, capture_timestamp_ns=None, manual=False, gyro_motion=0.0):
        """Fast preview localization on downsampled Y frame; asks Kotlin for full-res only when needed."""
        if self.captured_report is not None:
            return dumps({**self.captured_report, 'want_full_frame': False})
        began = time.perf_counter()
        gray_small = camera_image(data, width, height, rotation)
        report = self.tracker.observe(gray_small, capture_timestamp_ns)
        automatic_ready = self._automatic_capture_ready(report, capture_timestamp_ns, gyro_motion)
        self._pending_capture_trigger = 'manual' if manual else ('automatic' if automatic_ready else None)
        self.last_preview_report = dict(report)
        has_sheet = report.get('state') in ('stabilizing', 'locked', 'page_detected') and not report.get('too_small')
        if automatic_ready and not has_sheet and self.candidate_buffer:
            self._finalize_capture(report, began, capture_timestamp_ns, manual)
            report['want_full_frame'] = False
            self.last_report = report
            return dumps(report)
        want_full = bool(manual or has_sheet)
        report['want_full_frame'] = want_full
        self.last_report = report
        return dumps(report)

    def submit_full_frame(self, data, width, height, rotation, capture_timestamp_ns=None, manual=False, gyro_motion=0.0):
        """Retain a full-resolution frame in the burst buffer and finalize when ready."""
        if self.captured_report is not None:
            return dumps(self.captured_report)
        began = time.perf_counter()
        gray = camera_image(data, width, height, rotation)
        self.last_frame = gray
        report = dict(self.last_preview_report or {'state': 'searching'})
        self._record_candidate(gray, report, gyro_motion)
        if manual or self._pending_capture_trigger == 'automatic':
            self._finalize_capture(report, began, capture_timestamp_ns, manual)
        self.last_report = report
        return dumps(report)

    def observe_and_capture(self, data, width, height, rotation, capture_timestamp_ns=None, manual=False, gyro_motion=0.0):
        """Detect sheet, buffer recent frames over a brief stability window, and retain the sharpest frame."""
        if self.captured_report is not None:
            return dumps(self.captured_report)
        began = time.perf_counter()
        report = self._detect_only(data, width, height, rotation, capture_timestamp_ns)
        automatic_ready = self._automatic_capture_ready(report, capture_timestamp_ns, gyro_motion)
        has_sheet = report.get('state') in ('stabilizing', 'locked', 'page_detected') and not report.get('too_small')
        if self.last_frame is not None and (manual or has_sheet):
            self._record_candidate(self.last_frame, report, gyro_motion)
        if (automatic_ready or manual) and (self.candidate_buffer or self.last_frame is not None):
            self._finalize_capture(report, began, capture_timestamp_ns, manual)
        self.last_report = report
        return dumps(report)

    def analyze_captured(self, for_student=False):
        frames = self.candidate_frames or ([self.captured_frame] if self.captured_frame is not None else [])
        if not frames:
            raise ValueError('Chưa giữ được ảnh camera.')
        manual = self.capture_info.get('trigger') == 'manual'
        first_failure = None
        for index, frame in enumerate(frames):
            outcome = self._run_omr_dict(frame, manual=manual, for_student=for_student)
            if outcome.get('state') == 'result':
                outcome['candidates_tried'] = index + 1
                return dumps(outcome)
            if first_failure is None:
                first_failure = (frame, outcome)
            code = (outcome.get('error') or {}).get('code', '') if isinstance(outcome.get('error'), dict) else ''
            if code and code not in self.RETRYABLE_FAILURE_CODES:
                first_failure = (frame, outcome)
                break
        best_failed_frame, failure = first_failure
        code = (failure.get('error') or {}).get('code', '') if isinstance(failure.get('error'), dict) else ''
        failure['retryable'] = bool(code in self.RETRYABLE_FAILURE_CODES)
        failure['candidates_tried'] = len(frames)
        self.last_report = failure
        self.failure_frame = best_failed_frame
        self.failure_report = failure
        self.failure_metrics = self.tracker.last_metrics.copy()
        return dumps(failure)

    def detect_only(self, data, width, height, rotation, capture_timestamp_ns=None):
        """Find a paper outline or its four markers in the live Y frame.
        observe_and_capture applies the stabilization wait before retaining pixels.
        """
        self.last_report = self._detect_only(data, width, height, rotation, capture_timestamp_ns)
        return dumps(self.last_report)

    def analyze_file(self, file_path, manual=False):
        """Nhận ảnh tĩnh đã chụp (JPEG), chạy toàn bộ OMR pipeline.
        Đây là hàm được gọi SAU KHI Kotlin đã chụp ảnh tĩnh bằng ImageCapture.
        """
        image = cv2.imread(file_path)
        if image is None:
            return dumps({'state': 'searching', 'message': 'Không đọc được ảnh đã chụp.'})
        self.last_frame = image
        return self._run_omr(image, manual=manual)

    def analyze_last(self, manual=False):
        """Fallback: xử lý OMR trên last_frame nếu không có ImageCapture."""
        if self.last_frame is None:
            return dumps({'state': 'searching', 'message': 'Không có frame.'})
        return self._run_omr(self.last_frame, manual=manual)

    # Legacy: giữ lại để không break các test cũ
    def analyze(self, data, width, height, rotation, manual=False):
        return self.detect_only(data, width, height, rotation)

    def _detect_only(self, data, width, height, rotation, capture_timestamp_ns=None):
        if self.done:
            return {'state': 'done'}
        gray = camera_image(data, width, height, rotation)
        self.last_frame = gray
        return self.tracker.observe(gray, capture_timestamp_ns)

    def _run_omr(self, image, manual=False, for_student=False):
        return dumps(self._run_omr_dict(image, manual=manual, for_student=for_student))

    def _run_omr_dict(self, image, manual=False, for_student=False):
        """Run recognition and keep only the diagnostic grid used by the app."""
        result, artifacts = process_exam_sheet(image, self.template_path, grid_overlay=not for_student)
        if result['status'] != 'ok':
            code = result.get('error', {}).get('code', '') if isinstance(result.get('error'), dict) else ''
            failure = {
                'state': 'searching',
                'message': {
                    'orientation_failed': 'Thấy 4 góc nhưng bố cục chưa khớp mẫu. Kiểm tra đúng mẫu phiếu.',
                    'alignment_failed': 'Thấy 4 góc nhưng lệch chưa khớp. Giữ giấy phẳng.',
                    'image_too_blurry': 'Ảnh bị mờ. Giữ yên rồi thử lại.',
                    'marker_detection_failed': 'Mất marker khi chụp. Giữ yên và tránh vùng bị lóa.',
                }.get(code, 'Chưa đọc được phiếu: ' + str(result.get('error', ''))),
                'error': result.get('error'),
                'retryable': code in self.RETRYABLE_FAILURE_CODES,
            }
            self.last_report = failure
            self.failure_frame = image
            self.failure_report = failure
            self.failure_metrics = self.tracker.last_metrics.copy()
            return failure
        if for_student:
            from student_bridge import build_submission
            submission = build_submission(image, result)
            if 'error' in submission:
                return {'state': 'searching', 'message': submission['error'], 'retryable': False}
            self.done = True
            return {'state': 'result', 'submission': submission}
        self.failure_frame = None
        self.failure_report = None
        self.failure_metrics = None
        stamp = str(time.time_ns())
        result['capture'] = {'source': 'camera', 'id': stamp,
                             'stable_frames': self.tracker.stable_frames,
                             'trigger': 'manual' if manual else 'automatic', **self.capture_info}
        scan_dir = self.directory / 'scans'
        scan_dir.mkdir(exist_ok=True)
        grid_path = scan_dir / f'{stamp}_grid.png'
        image_path = scan_dir / f'{stamp}.png'
        for path, frame in ((image_path, image), (grid_path, artifacts.get('13_grid_overlay', image))):
            ok, encoded = cv2.imencode('.png', frame)
            if ok:
                path.write_bytes(encoded.tobytes())
        (scan_dir / f'{stamp}.json').write_text(dumps(result), encoding='utf-8')
        self.done = True
        self.last_report = {'state': 'result', 'capture_id': stamp}
        return {'state': 'result', 'result': result, 'grid_path': str(grid_path)}

    def diagnostic(self, device_json='{}'):
        frame = self.failure_frame if self.failure_frame is not None else self.last_frame
        if frame is None:
            raise ValueError('Chưa có khung camera để kiểm tra. Mở camera trước.')
        from omr.visualization import draw_markers
        from omr.template_loader import load_template
        report = {'app_version': '1.17', 'device': json.loads(device_json), 'capture': self.capture_info,
                  'opencv': cv2.__version__, 'quality': assess_quality(frame),
                  'last_response': self.failure_report if self.failure_report is not None else self.last_report,
                  'tracking': self.failure_metrics if self.failure_metrics is not None else self.tracker.last_metrics}
        template = load_template(self.template_path).data
        report['template'] = {k: template[k] for k in ('template_id', 'calibration_status', 'reference_sha256')}
        markers, corners = [], None
        try:
            markers = detect_markers(frame)
            corners = select_corner_markers(markers, frame.shape)
        except OMRError as exc:
            report['marker_error'] = {'code': exc.code, 'message': str(exc)}
        report['markers'] = [marker.to_dict() for marker in markers]
        report['corners'] = corners.tolist() if corners is not None else None
        
        frame_color = cv2.cvtColor(frame, cv2.COLOR_GRAY2BGR) if frame.ndim == 2 else frame
        overlay = draw_markers(frame_color, markers, corners)
        destination = self.directory / 'camera-diagnostic.zip'
        with zipfile.ZipFile(destination, 'w', zipfile.ZIP_DEFLATED) as archive:
            archive.writestr('diagnostic.json', dumps(report))
            for name, frame in (('camera.png', frame_color), ('markers.png', overlay)):
                ok, encoded = cv2.imencode('.png', frame)
                if not ok:
                    raise RuntimeError('Không lưu được khung chẩn đoán')
                archive.writestr(name, encoded.tobytes())
        return str(destination)

def key_skeleton(exam, subject, code, track, context_json='{}'):
    n1, n2, n3, _ = PROFILES[subject]
    context = json.loads(context_json)
    return dumps({'schema_version': 1, 'exam': exam, 'subject': subject, 'code': code,
                  'track': track if subject == 'Tin học' else '', 'tf_questions': list(range(1, n2 + 1)),
                  'phan_1': {str(q): '' for q in range(1, n1 + 1)},
                  'phan_2': {str(q): dict.fromkeys('abcd', '') for q in range(1, n2 + 1)},
                  'phan_3': {str(q): '' for q in range(1, n3 + 1)}, **context})

def save_key(directory, text, revision):
    key = json.loads(text)
    return dumps(AnswerKeyStore(Path(directory) / 'answer_keys').save(key, None if revision < 0 else revision))

def cache_key(directory, text):
    key = json.loads(text)
    return dumps(AnswerKeyStore(Path(directory) / 'answer_keys').cache(key))

def validate_key_json(text):
    from omr.grading import validate_key
    return dumps(validate_key(json.loads(text)))

def load_key(directory, exam, subject, code, track, context_json='{}'):
    context = json.loads(context_json)
    return dumps(AnswerKeyStore(Path(directory) / 'answer_keys').load(
        exam, subject, code, track, context.get('school_id', ''), context.get('academic_year_id', ''),
        context.get('grade_id', ''), context.get('class_id', ''), context.get('exam_id', '')))

def clear_cached_key(directory, exam, subject, code, track, context_json='{}'):
    context = json.loads(context_json)
    AnswerKeyStore(Path(directory) / 'answer_keys').path(
        exam, subject, code, track, context.get('school_id', ''), context.get('academic_year_id', ''),
        context.get('grade_id', ''), context.get('class_id', ''), context.get('exam_id', ''),
    ).unlink(missing_ok=True)


def _review_questions(result, subject):
    roster = result.get('grading', {}).get('answer_key', {})
    limits = PROFILES.get(subject)
    review = []
    for index, section in enumerate(('phan_1', 'phan_2', 'phan_3')):
        active = roster.get(section)
        limit = 6 if section == 'phan_2' and subject == 'Tin học' else limits[index] if limits else None
        for question, answer in sorted(result.get(section, {}).items(), key=lambda item: int(item[0])):
            if active is not None and question not in active:
                continue
            if active is None and limit is not None and int(question) > limit:
                continue
            fields = answer.items() if section == 'phan_2' else [('value', answer)]
            unclear = [field for field, decision in fields if answer_needs_review(decision)]
            if unclear:
                review.append({'section': section, 'question': question, 'fields': unclear})
    return review


def correct_result(directory, text, section, question, answers_json, exam, subject, track, context_json='{}'):
    result = json.loads(text)
    if section not in ('phan_1', 'phan_2', 'phan_3') or question not in result.get(section, {}):
        raise ValueError('Câu cần sửa không hợp lệ.')
    answers = json.loads(answers_json)
    if not isinstance(answers, dict) or not answers:
        raise ValueError('Hãy nhập bài làm trên phiếu.')
    targets = result[section][question]
    allowed = set('abcd') if section == 'phan_2' else {'value'}
    if not set(answers) <= allowed:
        raise ValueError('Ô cần sửa không hợp lệ.')
    for item, value in answers.items():
        decision = targets[item] if section == 'phan_2' else targets
        if not answer_needs_review(decision) and decision.get('source') != 'manual':
            raise ValueError('Ô này đã được đọc rõ và không cần xác nhận.')
        if isinstance(value, dict) and value.get('status') in ('blank', 'multiple', 'invalid'):
            status, value = value['status'], None
        else:
            status = 'ok'
            if section == 'phan_1' and value not in ('A', 'B', 'C', 'D'):
                raise ValueError('Chọn A, B, C hoặc D.')
            if section == 'phan_2' and value not in ('Dung', 'Sai'):
                raise ValueError('Chọn Đúng hoặc Sai.')
            if section == 'phan_3':
                numeric(value)
                value = value.strip()
        if 'original_recognition' not in decision:
            decision['original_recognition'] = json.loads(dumps(decision))
        decision.update(status=status, source='manual', confidence=1.0)
        decision['value' if section == 'phan_3' else 'answer'] = value
        if section != 'phan_3':
            decision['selected'] = value
        elif status in ('ok', 'blank'):
            groups = short_answer_columns(result.get('groups', {}), question)
            symbols = short_answer_symbols(value, groups) if value is not None else None
            for group, symbol in zip(groups, symbols or [None]*len(groups)):
                group['selected'] = symbol
    return grade_result(directory, dumps(result), exam, subject, track, context_json)


def grade_result(directory, text, exam, subject, track, context_json='{}'):
    result = json.loads(text)
    result.pop('grading', None)
    context = json.loads(context_json)
    try:
        result['grading'] = grade_with_store(
            result, AnswerKeyStore(Path(directory) / 'answer_keys'), exam, subject, track,
            context.get('school_id', ''), context.get('academic_year_id', ''), context.get('grade_id', ''),
            context.get('class_id', ''), context.get('exam_id', ''))
    except ValueError as exc:
        result['grading'] = {'status': 'unavailable', 'message': str(exc)}
    result['review_questions'] = _review_questions(result, subject)
    capture_id = result.get('capture', {}).get('id', '')
    if capture_id.isdigit():
        _save_graded_image(directory, capture_id, result)
        (Path(directory) / 'scans' / f'{capture_id}.json').write_text(dumps(result), encoding='utf-8')
    return dumps(result)


def _save_graded_image(directory, capture_id, result):
    from omr.local_warp import warp_with_mesh
    from omr.perspective import warp_sheet
    from omr.visualization import draw_graded_answers
    folder = Path(directory) / 'scans'
    image = cv2.imread(str(folder / f'{capture_id}.png'))
    alignment = result.get('alignment', {})
    if image is None or not alignment.get('canonical_size'):
        return
    size = tuple(alignment['canonical_size'][k] for k in ('width', 'height'))
    mesh = alignment.get('local_mesh')
    matrix = np.asarray(alignment['original_to_pre_refinement'] if mesh else alignment['original_to_canonical'])
    warped = warp_with_mesh(image, matrix, size, mesh) if mesh else warp_sheet(image, matrix, size)
    canvas = draw_graded_answers(warped, result)
    ok, encoded = cv2.imencode('.png', canvas)
    if not ok:
        raise ValueError('Không tạo được ảnh chấm điểm.')
    path = folder / f'{capture_id}_graded.png'
    path.write_bytes(encoded.tobytes())
    result['graded_image_path'] = str(path)
