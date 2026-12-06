from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends, HTTPException, Request, status
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.auth.rate_limit import login_rate_limiter
from app.auth.security import (
    create_token,
    get_current_user,
    hash_password,
    require_admin,
    resolve_active_user,
    verify_password,
)
from app.config import get_settings
from app.db import get_session
from app.models import Brand, User

router = APIRouter(tags=["auth"])


class LoginRequest(BaseModel):
    email: str
    password: str


class RefreshRequest(BaseModel):
    refresh_token: str


class CreateUserRequest(BaseModel):
    email: str
    full_name: str = Field(min_length=2, max_length=160)
    password: str = Field(min_length=8, max_length=128)
    role: str = Field(default="cs", pattern="^(admin|cs)$")


class UserPublic(BaseModel):
    id: str
    email: str
    full_name: str
    role: str
    brand_id: str
    brand_slug: str
    brand_name: str
    is_active: bool


class TokenResponse(BaseModel):
    access_token: str
    refresh_token: str
    token_type: str = "bearer"
    expires_in: int
    user: UserPublic


async def _to_user_public(user: User, session: AsyncSession) -> UserPublic:
    brand = (await session.execute(select(Brand).where(Brand.id == user.default_brand_id))).scalar_one()
    return UserPublic(
        id=user.id,
        email=user.email,
        full_name=user.full_name,
        role=user.role,
        brand_id=brand.id,
        brand_slug=brand.slug,
        brand_name=brand.name,
        is_active=user.is_active,
    )


@router.post("/api/v1/auth/login", response_model=TokenResponse)
async def login(
    payload: LoginRequest,
    request: Request,
    session: Annotated[AsyncSession, Depends(get_session)],
):
    email_norm = payload.email.strip().lower()
    client_ip = request.client.host if request.client else "unknown"
    rate_key = f"{client_ip}:{email_norm}"
    if login_rate_limiter.is_limited(rate_key):
        raise HTTPException(status_code=status.HTTP_429_TOO_MANY_REQUESTS, detail="RATE_LIMITED")

    res = await session.execute(select(User).where(User.email == email_norm))
    user = res.scalar_one_or_none()
    if user is None or not user.is_active or not verify_password(payload.password, user.password_hash):
        login_rate_limiter.record_failure(rate_key)
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="INVALID_CREDENTIALS")

    login_rate_limiter.reset_key(rate_key)
    settings = get_settings()
    return TokenResponse(
        access_token=create_token(user, "access"),
        refresh_token=create_token(user, "refresh"),
        expires_in=settings.access_token_expire_minutes * 60,
        user=await _to_user_public(user, session),
    )


@router.post("/api/v1/auth/refresh", response_model=TokenResponse)
async def refresh_token(payload: RefreshRequest, session: Annotated[AsyncSession, Depends(get_session)]):
    user = await resolve_active_user(payload.refresh_token, "refresh", session)
    settings = get_settings()
    return TokenResponse(
        access_token=create_token(user, "access"),
        refresh_token=create_token(user, "refresh"),
        expires_in=settings.access_token_expire_minutes * 60,
        user=await _to_user_public(user, session),
    )


@router.get("/api/v1/auth/me", response_model=UserPublic)
async def me(
    user: Annotated[User, Depends(get_current_user)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    return await _to_user_public(user, session)


@router.post("/api/v1/admin/users", response_model=UserPublic, status_code=status.HTTP_201_CREATED)
async def create_user(
    payload: CreateUserRequest,
    admin: Annotated[User, Depends(require_admin)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    email = payload.email.strip().lower()
    existing = (await session.execute(select(User).where(User.email == email))).scalar_one_or_none()
    if existing is not None:
        raise HTTPException(status_code=status.HTTP_409_CONFLICT, detail="EMAIL_EXISTS")

    user = User(
        email=email,
        full_name=payload.full_name.strip(),
        password_hash=hash_password(payload.password),
        role=payload.role,
        default_brand_id=admin.default_brand_id,
        is_active=True,
        token_version=1,
    )
    session.add(user)
    await session.commit()
    await session.refresh(user)
    return await _to_user_public(user, session)


@router.post("/api/v1/admin/users/{user_id}/revoke")
async def revoke_user(
    user_id: str,
    admin: Annotated[User, Depends(require_admin)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    user = (
        await session.execute(
            select(User).where(User.id == user_id, User.default_brand_id == admin.default_brand_id)
        )
    ).scalar_one_or_none()
    if user is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="USER_NOT_FOUND")
    if user.id == admin.id:
        raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail="CANNOT_REVOKE_SELF")

    user.is_active = False
    user.token_version += 1
    await session.commit()
    return {"status": "revoked", "user_id": user.id, "token_version": user.token_version}


@router.post("/api/v1/admin/users/{user_id}/reactivate")
async def reactivate_user(
    user_id: str,
    admin: Annotated[User, Depends(require_admin)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    user = (
        await session.execute(
            select(User).where(User.id == user_id, User.default_brand_id == admin.default_brand_id)
        )
    ).scalar_one_or_none()
    if user is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="USER_NOT_FOUND")
    user.is_active = True
    user.token_version += 1
    await session.commit()
    return {"status": "active", "user_id": user.id, "token_version": user.token_version}
