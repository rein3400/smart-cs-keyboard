from __future__ import annotations

import csv
import html
import io
from pathlib import Path
from typing import Annotated, Optional

from fastapi import APIRouter, Cookie, Depends, File, Form, Request, UploadFile, status
from fastapi.responses import HTMLResponse, PlainTextResponse, RedirectResponse
from fastapi.templating import Jinja2Templates
from sqlalchemy import delete, func, select
from sqlalchemy.ext.asyncio import AsyncSession

from app.auth.security import create_token, hash_password, resolve_active_user, verify_password
from app.config import get_settings
from app.db import get_session, next_faq_version
from app.faq.router import _normalize_shortcut, _reindex_utterances
from app.faq.search import recall_faqs
from app.integrations.anychat import detect_handover_trigger, split_into_human_bubbles
from app.llm.provider_config import (
    fetch_openrouter_models,
    mask_api_key,
    resolve_runtime_llm_config,
    upsert_brand_ai_config,
)
from app.llm.suggest import ChatTurn, generate_chat_suggestions
from app.models import (
    ActiveConversation,
    Brand,
    Faq,
    FaqUtterance,
    PronunciationRule,
    UsageEvent,
    User,
    VoicePersona,
    utcnow,
)
from app.voice.router import resolve_persona, synthesize_ogg_clip

TEMPLATES_DIR = Path(__file__).resolve().parent / "templates"
templates = Jinja2Templates(directory=str(TEMPLATES_DIR))
router = APIRouter(tags=["admin-ui"])


async def _get_admin_from_cookie(
    session: AsyncSession,
    admin_session: Optional[str],
) -> Optional[User]:
    if not admin_session:
        return None
    try:
        user = await resolve_active_user(admin_session, "access", session)
        return user if user.role == "admin" else None
    except Exception:
        return None


async def _common_stats(session: AsyncSession, brand_id: str) -> dict:
    faq_cnt = (
        await session.execute(
            select(func.count(Faq.id)).where(Faq.brand_id == brand_id, Faq.is_deleted.is_(False))
        )
    ).scalar_one()
    user_cnt = (
        await session.execute(
            select(func.count(User.id)).where(User.default_brand_id == brand_id, User.is_active.is_(True))
        )
    ).scalar_one()
    persona_cnt = (
        await session.execute(
            select(func.count(VoicePersona.id)).where(
                VoicePersona.brand_id == brand_id, VoicePersona.is_active.is_(True)
            )
        )
    ).scalar_one()
    conv_cnt = (
        await session.execute(
            select(func.count(ActiveConversation.id)).where(ActiveConversation.brand_id == brand_id)
        )
    ).scalar_one()
    event_cnt = (
        await session.execute(select(func.count(UsageEvent.id)).where(UsageEvent.brand_id == brand_id))
    ).scalar_one()
    brand = (await session.execute(select(Brand).where(Brand.id == brand_id))).scalar_one()
    ai_cfg = await resolve_runtime_llm_config(session, brand_id)
    badge = "OR" if ai_cfg.provider == "openrouter" else ("LOCAL" if ai_cfg.provider == "deterministic" else ai_cfg.provider[:6].upper())
    return {
        "brand": brand,
        "faq_cnt": faq_cnt,
        "user_cnt": user_cnt,
        "persona_cnt": persona_cnt,
        "conv_cnt": conv_cnt,
        "event_cnt": event_cnt,
        "ai_provider_badge": badge,
    }


@router.get("/", include_in_schema=False)
async def root_redirect():
    return RedirectResponse(url="/admin", status_code=status.HTTP_302_FOUND)


@router.get("/download", response_class=HTMLResponse)
async def mobile_apk_download_page(request: Request):
    settings = get_settings()
    server_url = settings.public_base_url.rstrip("/")
    if server_url == "http://127.0.0.1:8000":
        server_url = str(request.base_url).rstrip("/")
    return templates.TemplateResponse(
        request,
        "download.html",
        {
            "apk_download_url": settings.apk_download_url,
            "server_url": server_url,
        },
    )


@router.get("/admin/login", response_class=HTMLResponse)
async def admin_login_page(request: Request, error: Optional[str] = None):
    return templates.TemplateResponse(request, "login.html", {"error": error})


@router.post("/admin/login")
async def admin_login_submit(
    request: Request,
    session: Annotated[AsyncSession, Depends(get_session)],
    email: str = Form(...),
    password: str = Form(...),
):
    user = (
        await session.execute(select(User).where(User.email == email.strip().lower()))
    ).scalar_one_or_none()
    if user is None or not user.is_active or user.role != "admin" or not verify_password(password, user.password_hash):
        return templates.TemplateResponse(
            request,
            "login.html",
            {"error": "Email/password salah atau bukan akun Admin."},
            status_code=status.HTTP_401_UNAUTHORIZED,
        )
    tok = create_token(user, "access")
    resp = RedirectResponse(url="/admin", status_code=status.HTTP_303_SEE_OTHER)
    resp.set_cookie(
        "admin_session",
        tok,
        httponly=True,
        secure=(get_settings().app_env.lower() == "production"),
        samesite="lax",
        max_age=3600 * 8,
    )
    return resp


@router.post("/admin/logout")
async def admin_logout():
    resp = RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)
    resp.delete_cookie("admin_session")
    return resp


@router.get("/admin", response_class=HTMLResponse)
async def admin_faqs_page(
    request: Request,
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    q: str = "",
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    stats = await _common_stats(session, admin.default_brand_id)
    stmt = select(Faq).where(Faq.brand_id == admin.default_brand_id, Faq.is_deleted.is_(False))
    if q.strip():
        like = f"%{q.strip()}%"
        stmt = stmt.where(
            Faq.shortcut.ilike(like) | Faq.title.ilike(like) | Faq.answer_text.ilike(like)
        )
    faqs = (await session.execute(stmt.order_by(Faq.category.asc(), Faq.shortcut.asc()))).scalars().all()
    return templates.TemplateResponse(
        request,
        "faqs.html",
        {"active_tab": "faqs", "admin": admin, "faqs": faqs, "q": q, **stats},
    )


@router.post("/admin/faqs/create")
async def admin_faq_create(
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    shortcut: str = Form(...),
    category: str = Form(...),
    title: str = Form(...),
    answer_text: str = Form(...),
    utterances: str = Form(default=""),
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    norm_sc = _normalize_shortcut(shortcut)
    existing = (
        await session.execute(
            select(Faq).where(Faq.brand_id == admin.default_brand_id, Faq.shortcut == norm_sc)
        )
    ).scalar_one_or_none()
    ver = await next_faq_version(session, admin.default_brand_id)
    if existing is None:
        faq = Faq(
            brand_id=admin.default_brand_id,
            shortcut=norm_sc,
            category=category.strip().lower(),
            title=title.strip(),
            answer_text=answer_text.strip(),
            version=ver,
            is_deleted=False,
            updated_by=admin.id,
        )
        session.add(faq)
        await session.flush()
    else:
        faq = existing
        faq.category = category.strip().lower()
        faq.title = title.strip()
        faq.answer_text = answer_text.strip()
        faq.is_deleted = False
        faq.version = ver
        faq.updated_by = admin.id
        faq.updated_at = utcnow()

    utt_list = [line.strip() for line in utterances.splitlines() if line.strip()]
    await _reindex_utterances(session, faq, utt_list)
    await session.commit()
    return RedirectResponse(url="/admin", status_code=status.HTTP_303_SEE_OTHER)


@router.get("/admin/faqs/template.csv")
async def admin_faq_csv_template(
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)
    sample = (
        "shortcut,category,title,answer_text,utterances\n"
        "/biaya-itp,pembayaran,Biaya Tes TOEFL ITP,\"Halo Kak, biaya tes TOEFL ITP Rp 650.000.\",\"harga itp brp|biaya toefl itp\"\n"
    )
    return PlainTextResponse(
        content=sample,
        media_type="text/csv",
        headers={"Content-Disposition": 'attachment; filename="osee-faq-template.csv"'},
    )


@router.post("/admin/faqs/import-csv")
async def admin_faq_import_csv(
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    file: UploadFile = File(...),
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)
    raw = (await file.read()).decode("utf-8-sig", errors="replace")
    reader = csv.DictReader(io.StringIO(raw))
    required = {"shortcut", "category", "title", "answer_text"}
    if reader.fieldnames and required.issubset(set(reader.fieldnames)):
        for row in reader:
            shortcut = _normalize_shortcut(row["shortcut"])
            if len(shortcut) < 2 or not (row["answer_text"] or "").strip():
                continue
            utts = [u.strip() for u in (row.get("utterances") or "").split("|") if u.strip()]
            existing = (
                await session.execute(
                    select(Faq).where(Faq.brand_id == admin.default_brand_id, Faq.shortcut == shortcut)
                )
            ).scalar_one_or_none()
            ver = await next_faq_version(session, admin.default_brand_id)
            if existing is None:
                faq = Faq(
                    brand_id=admin.default_brand_id,
                    shortcut=shortcut,
                    category=row["category"].strip().lower(),
                    title=row["title"].strip(),
                    answer_text=row["answer_text"].strip(),
                    tts_override=(row.get("tts_override") or "").strip() or None,
                    version=ver,
                    is_deleted=False,
                    updated_by=admin.id,
                )
                session.add(faq)
                await session.flush()
            else:
                faq = existing
                faq.category = row["category"].strip().lower()
                faq.title = row["title"].strip()
                faq.answer_text = row["answer_text"].strip()
                faq.is_deleted = False
                faq.version = ver
                faq.updated_by = admin.id
                faq.updated_at = utcnow()
            await _reindex_utterances(session, faq, utts)
        await session.commit()
    return RedirectResponse(url="/admin", status_code=status.HTTP_303_SEE_OTHER)


@router.get("/admin/faqs/{faq_id}/edit", response_class=HTMLResponse)
async def admin_faq_edit_page(
    faq_id: str,
    request: Request,
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)
    faq = (
        await session.execute(select(Faq).where(Faq.id == faq_id, Faq.brand_id == admin.default_brand_id))
    ).scalar_one_or_none()
    if faq is None:
        return RedirectResponse(url="/admin", status_code=status.HTTP_303_SEE_OTHER)
    utts = (
        await session.execute(select(FaqUtterance).where(FaqUtterance.faq_id == faq.id))
    ).scalars().all()
    utt_lines = [u.utterance_text for u in utts if u.utterance_text.strip().lower() != faq.title.strip().lower()]
    stats = await _common_stats(session, admin.default_brand_id)
    return templates.TemplateResponse(
        request,
        "faq_edit.html",
        {
            "active_tab": "faqs",
            "admin": admin,
            "faq": faq,
            "utterances_text": "\n".join(utt_lines),
            **stats,
        },
    )


@router.post("/admin/faqs/{faq_id}/edit")
async def admin_faq_edit_submit(
    faq_id: str,
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    shortcut: str = Form(...),
    category: str = Form(...),
    title: str = Form(...),
    answer_text: str = Form(...),
    tts_override: str = Form(default=""),
    utterances: str = Form(default=""),
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)
    faq = (
        await session.execute(select(Faq).where(Faq.id == faq_id, Faq.brand_id == admin.default_brand_id))
    ).scalar_one_or_none()
    if faq is not None:
        faq.shortcut = _normalize_shortcut(shortcut)
        faq.category = category.strip().lower()
        faq.title = title.strip()
        faq.answer_text = answer_text.strip()
        faq.tts_override = tts_override.strip() or None
        faq.version = await next_faq_version(session, admin.default_brand_id)
        faq.updated_by = admin.id
        faq.updated_at = utcnow()
        utt_list = [line.strip() for line in utterances.splitlines() if line.strip()]
        await _reindex_utterances(session, faq, utt_list)
        await session.commit()
    return RedirectResponse(url="/admin", status_code=status.HTTP_303_SEE_OTHER)


@router.post("/admin/faqs/{faq_id}/delete")
async def admin_faq_delete(
    faq_id: str,
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    faq = (
        await session.execute(select(Faq).where(Faq.id == faq_id, Faq.brand_id == admin.default_brand_id))
    ).scalar_one_or_none()
    if faq is not None:
        faq.is_deleted = True
        faq.version = await next_faq_version(session, admin.default_brand_id)
        faq.updated_by = admin.id
        faq.updated_at = utcnow()
        await session.commit()
    return RedirectResponse(url="/admin", status_code=status.HTTP_303_SEE_OTHER)


@router.post("/admin/partials/recall-test", response_class=HTMLResponse)
async def admin_recall_test_partial(
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    query: str = Form(...),
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return HTMLResponse("<div class='text-rose-400 text-sm'>Sesi habis, silakan login ulang.</div>", status_code=401)

    cands, ms = await recall_faqs(session, admin.default_brand_id, query, top_k=3)
    items_html = []
    for idx, c in enumerate(cands, 1):
        pct = int(round(c.score * 100))
        items_html.append(
            f"<div class='p-3 rounded-xl bg-[#F9FAFB] border border-[#E4E7EC]'>"
            f"<div class='flex items-center justify-between text-xs mb-1'>"
            f"<span class='font-mono font-semibold text-[#0F766E]'>#{idx} {c.shortcut}</span>"
            f"<span class='px-2 py-0.5 rounded-full bg-emerald-50 border border-emerald-200 text-emerald-700 text-[11px] font-medium'>{pct}%</span>"
            f"</div>"
            f"<div class='font-semibold text-xs text-[#101828]'>{c.title}</div>"
            f"<p class='text-xs text-[#475467] mt-1 leading-relaxed'>{c.answer_text}</p>"
            f"</div>"
        )
    header = f"<div class='text-[11px] text-[#667085] mb-2'>Latency: <strong class='text-[#0F766E]'>{ms} ms</strong> • Zero-PII</div>"
    return HTMLResponse(header + "<div class='space-y-2'>" + "".join(items_html) + "</div>")


@router.get("/admin/voice", response_class=HTMLResponse)
async def admin_voice_page(
    request: Request,
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    stats = await _common_stats(session, admin.default_brand_id)
    personas = (
        await session.execute(
            select(VoicePersona).where(VoicePersona.brand_id == admin.default_brand_id).order_by(VoicePersona.code)
        )
    ).scalars().all()
    rules = (
        await session.execute(
            select(PronunciationRule)
            .where(PronunciationRule.brand_id == admin.default_brand_id)
            .order_by(PronunciationRule.priority.asc())
        )
    ).scalars().all()
    return templates.TemplateResponse(
        request,
        "voice.html",
        {"active_tab": "voice", "admin": admin, "personas": personas, "rules": rules, **stats},
    )


@router.post("/admin/voice/pronunciation/create")
async def admin_pronunciation_create(
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    source_term: str = Form(...),
    spoken_form: str = Form(...),
    priority: int = Form(default=50),
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    session.add(
        PronunciationRule(
            brand_id=admin.default_brand_id,
            source_term=source_term.strip(),
            spoken_form=spoken_form.strip(),
            is_regex=False,
            priority=priority,
        )
    )
    await session.commit()
    return RedirectResponse(url="/admin/voice", status_code=status.HTTP_303_SEE_OTHER)


@router.post("/admin/voice/pronunciation/{rule_id}/delete")
async def admin_pronunciation_delete(
    rule_id: str,
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    await session.execute(
        delete(PronunciationRule).where(
            PronunciationRule.id == rule_id, PronunciationRule.brand_id == admin.default_brand_id
        )
    )
    await session.commit()
    return RedirectResponse(url="/admin/voice", status_code=status.HTTP_303_SEE_OTHER)


@router.post("/admin/partials/tts-test", response_class=HTMLResponse)
async def admin_tts_test_partial(
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    text: str = Form(...),
    persona_id: Optional[str] = Form(default=None),
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return HTMLResponse("<div class='text-rose-400 text-sm'>Sesi habis.</div>", status_code=401)

    persona = await resolve_persona(session, admin.default_brand_id, persona_id or None)
    clip, norm, provider, hit, ms = await synthesize_ogg_clip(
        session=session,
        brand_id=admin.default_brand_id,
        user_id=admin.id,
        raw_text=text,
        persona=persona,
    )
    url = f"/api/v1/voice/audio/{clip.id}.ogg"
    return HTMLResponse(
        f"<div class='p-4 rounded-xl bg-[#F9FAFB] border border-[#E4E7EC] space-y-2'>"
        f"<div class='flex items-center justify-between text-xs text-[#667085]'>"
        f"<span>Provider: <strong class='text-[#0F766E]'>{provider}</strong> ({persona.label})</span>"
        f"<span class='font-mono'>{clip.duration_ms/1000:.1f}s • {ms} ms • {'HIT' if hit else 'MISS'}</span>"
        f"</div>"
        f"<div class='text-xs text-[#344054]'><span class='text-[#667085]'>Normalized ID:</span> {norm}</div>"
        f"<audio controls src='{url}' class='w-full mt-2'></audio>"
        f"</div>"
    )


@router.get("/admin/users", response_class=HTMLResponse)
async def admin_users_page(
    request: Request,
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    stats = await _common_stats(session, admin.default_brand_id)
    users = (
        await session.execute(
            select(User).where(User.default_brand_id == admin.default_brand_id).order_by(User.created_at.desc())
        )
    ).scalars().all()
    return templates.TemplateResponse(
        request,
        "users.html",
        {"active_tab": "users", "admin": admin, "users": users, **stats},
    )


@router.post("/admin/users/create")
async def admin_user_create(
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    email: str = Form(...),
    full_name: str = Form(...),
    password: str = Form(...),
    role: str = Form(default="cs"),
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    norm_email = email.strip().lower()
    exists = (await session.execute(select(User).where(User.email == norm_email))).scalar_one_or_none()
    if exists is None:
        session.add(
            User(
                email=norm_email,
                full_name=full_name.strip(),
                password_hash=hash_password(password),
                role=role if role in ("admin", "cs") else "cs",
                default_brand_id=admin.default_brand_id,
                is_active=True,
                token_version=1,
            )
        )
        await session.commit()
    return RedirectResponse(url="/admin/users", status_code=status.HTTP_303_SEE_OTHER)


@router.post("/admin/users/{user_id}/toggle")
async def admin_user_toggle(
    user_id: str,
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    u = (
        await session.execute(
            select(User).where(User.id == user_id, User.default_brand_id == admin.default_brand_id)
        )
    ).scalar_one_or_none()
    if u is not None and u.id != admin.id:
        u.is_active = not u.is_active
        u.token_version += 1
        await session.commit()
    return RedirectResponse(url="/admin/users", status_code=status.HTTP_303_SEE_OTHER)


@router.get("/admin/anychat", response_class=HTMLResponse)
async def admin_anychat_page(
    request: Request,
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    stats = await _common_stats(session, admin.default_brand_id)
    convs = (
        await session.execute(
            select(ActiveConversation)
            .where(ActiveConversation.brand_id == admin.default_brand_id)
            .order_by(ActiveConversation.last_inbound_at.desc())
            .limit(20)
        )
    ).scalars().all()
    settings = get_settings()
    return templates.TemplateResponse(
        request,
        "anychat.html",
        {
            "active_tab": "anychat",
            "admin": admin,
            "convs": convs,
            "public_base_url": settings.public_base_url,
            "wa_configured": bool(settings.wa_cloud_phone_number_id and settings.wa_cloud_access_token),
            "anychat_configured": bool(settings.anychat_api_base_url and settings.anychat_api_key),
            **stats,
        },
    )


@router.post("/admin/partials/anychat-sim", response_class=HTMLResponse)
async def admin_anychat_sim_partial(
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    message: str = Form(...),
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return HTMLResponse("<div class='text-rose-400 text-sm'>Sesi habis.</div>", status_code=401)

    cands, ms = await recall_faqs(session, admin.default_brand_id, message, top_k=3)
    top = cands[0] if cands else None
    reason = detect_handover_trigger(message, top.category if top else None, top.score if top else 0.0)
    if reason or top is None:
        return HTMLResponse(
            f"<div class='p-4 rounded-xl bg-amber-50 border border-amber-200'>"
            f"<div class='text-xs font-bold text-amber-800'>HANDOVER TO HUMAN CS ({reason}) • {ms} ms</div>"
            f"<p class='text-xs text-amber-700 mt-1'>Bot otomatis diam dan chat dialihkan ke Live Chat AnyChat.one untuk dibalas CS dengan Smart Keyboard.</p>"
            f"</div>"
        )
    bubbles = split_into_human_bubbles(top.answer_text)
    bub_html = "".join(
        f"<div class='p-2.5 rounded-lg bg-white border border-emerald-200 text-xs text-[#101828]'>"
        f"<span class='text-[#0F766E] font-mono font-semibold'>[+{b['delay_seconds']}s]</span> {b['text']}</div>"
        for b in bubbles
    )
    return HTMLResponse(
        f"<div class='p-4 rounded-xl bg-emerald-50 border border-emerald-200 space-y-2'>"
        f"<div class='text-xs font-bold text-emerald-800'>AUTO-REPLY ({top.shortcut}, {int(top.score*100)}%, {ms} ms)</div>"
        f"{bub_html}</div>"
    )


@router.get("/admin/ai", response_class=HTMLResponse)
async def admin_ai_settings_page(
    request: Request,
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    saved: int = 0,
    error: str = "",
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    stats = await _common_stats(session, admin.default_brand_id)
    ai_cfg = await resolve_runtime_llm_config(session, admin.default_brand_id)
    error_msg = ""
    if error == "model_required":
        error_msg = "Model wajib dipilih sendiri dari daftar OpenRouter (atau ketik slug model) sebelum menyimpan."
    return templates.TemplateResponse(
        request,
        "ai_settings.html",
        {
            "active_tab": "ai",
            "admin": admin,
            "ai_cfg": ai_cfg,
            "has_api_key": bool(ai_cfg.api_key),
            "api_key_masked": mask_api_key(ai_cfg.api_key),
            "saved": bool(saved),
            "error_msg": error_msg,
            **stats,
        },
    )


@router.post("/admin/ai")
async def admin_ai_settings_save(
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    provider: str = Form(default="openrouter"),
    model: str = Form(default=""),
    api_key: str = Form(default=""),
    clear_api_key: Optional[str] = Form(default=None),
    base_url: str = Form(default=""),
    temperature: str = Form(default="0.35"),
    default_greeting: str = Form(default="Halo Kak"),
    system_prompt_rules: str = Form(default=""),
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    try:
        await upsert_brand_ai_config(
            session=session,
            brand_id=admin.default_brand_id,
            updated_by=admin.id,
            provider=provider,
            model=model,
            api_key=api_key,
            clear_api_key=bool(clear_api_key),
            base_url=base_url,
            temperature=temperature,
            default_greeting=default_greeting,
            system_prompt_rules=system_prompt_rules,
        )
    except ValueError:
        return RedirectResponse(url="/admin/ai?error=model_required", status_code=status.HTTP_303_SEE_OTHER)
    return RedirectResponse(url="/admin/ai?saved=1", status_code=status.HTTP_303_SEE_OTHER)


@router.get("/admin/partials/openrouter-models", response_class=HTMLResponse)
async def admin_openrouter_models_partial(
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    q: str = "",
    free_only: int = 0,
    refresh: int = 0,
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return HTMLResponse("<div class='text-rose-500 text-xs'>Sesi habis, silakan login ulang.</div>", status_code=401)

    ai_cfg = await resolve_runtime_llm_config(session, admin.default_brand_id)
    models, err = await fetch_openrouter_models(
        api_key=ai_cfg.api_key if ai_cfg.provider == "openrouter" else "",
        q=q,
        free_only=bool(free_only),
        limit=60,
        force_refresh=bool(refresh),
    )
    if err and not models:
        return HTMLResponse(
            f"<div class='p-3 rounded-xl bg-amber-50 border border-amber-200 text-xs text-amber-800'>{html.escape(err)}</div>"
        )
    if not models:
        return HTMLResponse(
            "<div class='p-3 rounded-xl bg-[#F9FAFB] border border-[#E4E7EC] text-xs text-[#667085]'>Tidak ada model cocok dengan pencarian tersebut.</div>"
        )

    rows = []
    for m in models:
        mid_esc = html.escape(m.id, quote=True)
        name_esc = html.escape(m.name)
        ctx_k = f"{m.context_length // 1000}k" if m.context_length >= 1000 else str(m.context_length)
        price_badge = (
            "<span class='px-1.5 py-0.5 rounded bg-emerald-50 border border-emerald-200 text-emerald-700 font-semibold text-[10px]'>FREE</span>"
            if m.is_free
            else f"<span class='text-[10px] font-mono text-[#667085]'>{html.escape(m.prompt_price_per_m)}</span>"
        )
        selected_cls = "border-[#0D9488] bg-brand-50" if m.id == ai_cfg.model else "border-[#E4E7EC] bg-white hover:bg-[#F9FAFB]"
        rows.append(
            f"<button type='button' data-model-id='{mid_esc}' "
            f"onclick=\"selectOpenRouterModel(this.dataset.modelId)\" "
            f"class='w-full text-left px-3 py-2 rounded-xl border {selected_cls} transition flex items-center justify-between gap-2'>"
            f"<div class='min-w-0'>"
            f"<div class='text-xs font-semibold text-[#101828] truncate'>{name_esc}</div>"
            f"<div class='text-[11px] font-mono text-[#0F766E] truncate'>{mid_esc}</div>"
            f"</div>"
            f"<div class='flex items-center gap-1.5 shrink-0'>"
            f"<span class='text-[10px] font-mono text-[#667085] bg-[#F2F4F7] px-1.5 py-0.5 rounded'>{ctx_k}</span>"
            f"{price_badge}"
            f"</div>"
            f"</button>"
        )
    count_hdr = f"<div class='text-[11px] text-[#667085] mb-1.5'>Menampilkan <strong>{len(models)}</strong> model OpenRouter — klik salah satu untuk memilih:</div>"
    return HTMLResponse(count_hdr + "<div class='max-h-64 overflow-y-auto space-y-1.5 pr-1'>" + "".join(rows) + "</div>")


@router.post("/admin/partials/ai-suggest-test", response_class=HTMLResponse)
async def admin_ai_suggest_test_partial(
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    customer_message: str = Form(...),
    cs_draft: str = Form(default=""),
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return HTMLResponse("<div class='text-rose-500 text-xs'>Sesi habis, silakan login ulang.</div>", status_code=401)

    brand = (await session.execute(select(Brand).where(Brand.id == admin.default_brand_id))).scalar_one()
    result = await generate_chat_suggestions(
        session=session,
        brand_id=brand.id,
        messages=[ChatTurn(role="customer", text=customer_message.strip())],
        cs_draft=cs_draft.strip() or None,
        brand_rules=brand.system_prompt_rules,
        default_greeting=brand.default_greeting,
        max_suggestions=3,
    )
    cards = []
    for s in result.suggestions:
        cards.append(
            f"<div class='p-3 rounded-xl bg-[#F9FAFB] border border-[#E4E7EC]'>"
            f"<div class='text-[11px] font-semibold text-[#0F766E] mb-1'>{html.escape(s.label)}</div>"
            f"<p class='text-xs text-[#101828] leading-relaxed'>{html.escape(s.text)}</p>"
            f"</div>"
        )
    err_html = ""
    if result.llm_error:
        err_html = (
            f"<div class='p-2.5 rounded-lg bg-amber-50 border border-amber-200 text-[11px] text-amber-800 mb-2'>"
            f"{html.escape(result.llm_error)}</div>"
        )
    model_str = f" • <code>{html.escape(result.model or '')}</code>" if result.model else ""
    meta = (
        f"<div class='text-[11px] text-[#667085] mb-2'>"
        f"Provider: <strong class='text-[#0F766E]'>{html.escape(result.provider)}</strong>{model_str} • "
        f"<strong class='font-mono'>{result.latency_ms} ms</strong> • Zero-PII</div>"
    )
    return HTMLResponse(meta + err_html + "<div class='space-y-2'>" + "".join(cards) + "</div>")
