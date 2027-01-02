"""Managed product images. Only generated names are routable."""
import hashlib
import json
import re
import secrets
import shutil
from uuid import uuid4

from fastapi import APIRouter, HTTPException, Request
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import FileResponse
from PIL import Image
from pydantic import BaseModel, ConfigDict, Field, ValidationError
from starlette.datastructures import UploadFile
from starlette.formparsers import MultiPartException, MultiPartParser

from catalog import PRODUCT, require_product
from customer import User, fail
import merchant
from migration import now
import production

router = APIRouter()
admin = APIRouter(prefix=PRODUCT + '/images')
FILE_NAME = re.compile(r'[a-f0-9]{32}\.(png|jpg|webp)')
FORMATS = {'PNG': ('png', 'image/png'), 'JPEG': ('jpg', 'image/jpeg'), 'WEBP': ('webp', 'image/webp')}


def location(store, name):
    if not re.fullmatch('[a-zA-Z0-9_-]+', store) or not FILE_NAME.fullmatch(name):
        raise HTTPException(404, '图片不存在')
    try:
        root = production.media_root()
    except ValueError:
        raise HTTPException(503, '请配置仓库外的图片目录')
    path = root / store / name
    if path.resolve() != path or production.in_repository(path.parent):
        raise HTTPException(404, '图片不存在')
    return path


@router.get('/api/v1/stores/{store_id}/media/{file_name}')
def download(store_id: str, file_name: str, request: Request):
    if b'%2e' in request.scope['raw_path'].lower() or store_id != (merchant.current.get().id or 'default'):
        raise HTTPException(404, '图片不存在')
    path = location(store_id, file_name)
    with merchant.database() as db:
        image = db.execute('''SELECT sha256,mime_type FROM product_images WHERE file_name=?
                              UNION ALL SELECT sha256,mime_type FROM review_images WHERE store_id=? AND file_name=?''',
                           (file_name, store_id, file_name)).fetchone()
    if not image or not path.is_file():
        raise HTTPException(404, '图片不存在')
    return FileResponse(path, media_type=image['mime_type'], headers={
        'Content-Disposition': 'inline', 'ETag': '"' + image['sha256'] + '"', 'X-Content-Type-Options': 'nosniff',
        'Cache-Control': 'public, max-age=86400, immutable'})


def images(db, code):
    rows = db.execute("""SELECT id,url,mime_type,size_bytes,width,height,is_primary,sort_order FROM product_images
                         WHERE product_code=? ORDER BY is_primary DESC,sort_order,id""", (code,))
    return [dict(row) | dict(is_primary=bool(row['is_primary'])) for row in rows]


def refresh(db, code):
    rows = images(db, code)
    if rows and not rows[0]['is_primary']:
        db.execute('UPDATE product_images SET is_primary=1,updated_at=? WHERE id=?', (now(), rows[0]['id']))
        rows[0]['is_primary'] = True
    primary = rows[0]['url'] if rows else ''
    gallery = [row['url'] for row in rows[1:]]
    db.execute('''UPDATE products SET primary_image_url=?,gallery_urls_json=?,updated_at=?,version=version+1
                  WHERE code=?''', (primary, json.dumps(gallery), now(), code))
    return dict(images=rows, primary_image_url=primary, gallery_urls=gallery)


@admin.get('')
def list_images(store_id: str, code: str):
    with merchant.database() as db:
        require_product(db, code)
        return dict(images=images(db, code))


class UploadOptions(BaseModel):
    model_config = ConfigDict(extra='forbid')
    is_primary: bool = False
    sort_order: int | None = Field(None, ge=-2**31, lt=2**31)


class LimitedParser(MultiPartParser):
    size = 0

    def on_part_data(self, data, start, end):
        if self._current_part.file:
            self.size += end - start
            if self.size > self.limit:
                fail(413, 'IMAGE_TOO_LARGE', '图片超过大小限制')
        super().on_part_data(data, start, end)


UPLOAD = {'requestBody': {'required': True, 'content': {'multipart/form-data': {'schema': {
    'type': 'object', 'required': ['file'], 'properties': {'file': {'type': 'string', 'format': 'binary'},
    'is_primary': {'type': 'boolean'}, 'sort_order': {'type': 'integer'}}}}}}}


@admin.post('', status_code=201, openapi_extra=UPLOAD)
async def upload(store_id: str, code: str, request: Request):
    return await receive_image(store_id, request, code=code)


@router.post('/api/v1/stores/{store_id}/review-images', status_code=201, openapi_extra={
    'requestBody': {'required': True, 'content': {'multipart/form-data': {'schema': {
        'type': 'object', 'required': ['file'], 'properties': {'file': {'type': 'string', 'format': 'binary'}}}}}}})
async def upload_review_image(store_id: str, user: User, request: Request):
    def authorize():
        with merchant.database() as db:
            require_completed(db, store_id, user)

    await run_in_threadpool(authorize)
    return await receive_image(store_id, request, user=user)


def require_completed(db, store, user):
    if not db.execute('''SELECT 1 FROM orders WHERE store_id=? AND customer_id=?
                         AND status='COMPLETED' LIMIT 1''', (store, user)).fetchone():
        fail(409, 'ORDER_NOT_REVIEWABLE', '确认收货后才可上传晒单图')


async def receive_image(store_id, request, code=None, user=None):
    try:
        limit = production.media_limit()
    except ValueError:
        limit = 0
    if not 65536 <= limit <= 10485760:
        raise HTTPException(503, '图片大小配置无效')

    async def bounded():
        received = 0
        async for chunk in request.stream():
            received += len(chunk)
            if received > limit + 65536:
                fail(413, 'IMAGE_TOO_LARGE', '图片超过大小限制')
            yield chunk

    try:
        parser = LimitedParser(request.headers, bounded(), max_files=1, max_fields=2, max_part_size=128)
        parser.limit = limit
        form = await parser.parse()
    except (ValueError, MultiPartException, KeyError):
        fail(400, 'INVALID_IMAGE_FORMAT', '请上传图片文件')
    try:
        file = form.get('file')
        if not isinstance(file, UploadFile):
            fail(400, 'INVALID_IMAGE_FORMAT', '缺少图片文件')
        if user and set(form) != {'file'}:
            fail(422, 'INVALID_IMAGE_FORMAT', '请只上传一张晒单图')
        try:
            options = UploadOptions(**{key: value for key, value in form.items() if key != 'file'})
        except ValidationError:
            fail(422, 'INVALID_IMAGE_FORMAT', '请检查主图与排序参数')
        return await run_in_threadpool(store_image, store_id, code, file, options, user)
    finally:
        await form.close()


def store_image(store, code, upload, options, user=None):
    stream = upload.file
    try:
        with Image.open(stream, formats=list(FORMATS)) as image:
            ext, mime = FORMATS[image.format]
            width, height = image.size
            if not width or not height or width * height > 25000000 or getattr(image, 'is_animated', False):
                raise ValueError()
            image.load()
    except (OSError, ValueError, SyntaxError, Image.DecompressionBombError):
        fail(400, 'INVALID_IMAGE_FORMAT', '仅支持有效的 PNG、JPEG、WebP 静态图片')
    stream.seek(0)
    digest = hashlib.file_digest(stream, 'sha256').hexdigest()
    stream.seek(0)
    name, identifier = uuid4().hex + '.' + ext, ('rimg_' if user else 'img_') + secrets.token_hex(8)
    path = location(store, name)
    path.parent.mkdir(parents=True, exist_ok=True)
    url = f'/api/v1/stores/{store}/media/{name}'
    written = False
    try:
        with path.open('xb') as output:
            written = True
            shutil.copyfileobj(stream, output)
        with merchant.database() as db:
            db.execute('BEGIN IMMEDIATE')
            if user:
                require_completed(db, store, user)
                db.execute('''INSERT INTO review_images(id,store_id,customer_id,file_name,url,mime_type,
                              size_bytes,width,height,sha256,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)''',
                           (identifier, store, user, name, url, mime, upload.size, width, height, digest, now()))
                return dict(image=dict(id=identifier, url=url, mime_type=mime, size_bytes=upload.size,
                                       width=width, height=height))
            require_product(db, code)
            existing = images(db, code)
            if len(existing) >= 10:
                fail(422, 'PRODUCT_IMAGE_LIMIT_EXCEEDED', '每件商品最多上传 10 张图片')
            stamp = now()
            if options.is_primary:
                db.execute('UPDATE product_images SET is_primary=0,updated_at=? WHERE product_code=?', (stamp, code))
            position = options.sort_order if options.sort_order is not None else len(existing)
            db.execute('''INSERT INTO product_images(id,product_code,file_name,url,mime_type,size_bytes,width,height,
                          sha256,is_primary,sort_order,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)''',
                       (identifier, code, name, url, mime, upload.size, width, height, digest,
                        not existing or options.is_primary, position, stamp, stamp))
            result = refresh(db, code)
            result['image'] = next(row for row in result['images'] if row['id'] == identifier)
        return result
    except Exception:
        if written:
            path.unlink(missing_ok=True)
        raise


class Reorder(BaseModel):
    model_config = ConfigDict(extra='forbid')
    image_ids: list[str] = Field(min_length=1, max_length=10)
    primary_image_id: str | None = None


@admin.put('/reorder')
def reorder(store_id: str, code: str, body: Reorder):
    with merchant.database() as db:
        db.execute('BEGIN IMMEDIATE')
        require_product(db, code)
        rows = images(db, code)
        if (len(rows) != len(body.image_ids) or {row['id'] for row in rows} != set(body.image_ids)
                or body.primary_image_id is not None and body.primary_image_id not in body.image_ids):
            raise HTTPException(422, '图片列表与商品不匹配')
        primary = body.primary_image_id or rows[0]['id']
        db.execute('UPDATE product_images SET is_primary=0 WHERE product_code=?', (code,))
        db.executemany('UPDATE product_images SET sort_order=?,is_primary=?,updated_at=? WHERE id=?',
                       [(index, identifier == primary, now(), identifier) for index, identifier in enumerate(body.image_ids)])
        return refresh(db, code)


@admin.delete('/{image_id}')
def delete_image(store_id: str, code: str, image_id: str):
    with merchant.database() as db:
        db.execute('BEGIN IMMEDIATE')
        row = db.execute('SELECT * FROM product_images WHERE id=? AND product_code=?', (image_id, code)).fetchone()
        if not row:
            raise HTTPException(404, '图片不存在')
        if db.execute('''SELECT 1 FROM products WHERE code<>? AND (primary_image_url=? OR EXISTS
                         (SELECT 1 FROM json_each(gallery_urls_json) WHERE value=?))
                         UNION ALL SELECT 1 FROM product_skus WHERE product_code<>? AND retired=0 AND image_url=?
                         LIMIT 1''', (code, row['url'], row['url'], code, row['url'])).fetchone():
            fail(409, 'IMAGE_IN_USE', '其他商品或规格仍在使用这张图片，请先解除引用再删除')
        path = location(store_id, row['file_name'])
        db.execute('DELETE FROM product_images WHERE id=?', (image_id,))
        db.execute("""UPDATE product_skus SET image_url='',updated_at=?,version=version+1
                      WHERE product_code=? AND image_url=?""", (now(), code, row['url']))
        result = refresh(db, code)
    path.unlink(missing_ok=True)
    return result
