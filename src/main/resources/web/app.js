"use strict";

const elements = {
    status: document.getElementById("status"),
    message: document.getElementById("message"),
    uploadedCard: document.getElementById("uploaded-card"),
    uploadedPhoto: document.getElementById("uploaded-photo"),
    plantList: document.getElementById("plant-list"),
    listingList: document.getElementById("listing-list"),
    cartList: document.getElementById("cart-list"),
    cameraButton: document.getElementById("camera-button"),
    fileButton: document.getElementById("file-button"),
    checkoutButton: document.getElementById("checkout-button"),
    imageInput: document.getElementById("image-input"),
    cameraInput: document.getElementById("camera-input"),
    cameraDialog: document.getElementById("camera-dialog"),
    cameraPreview: document.getElementById("camera-preview"),
    cameraHint: document.getElementById("camera-hint"),
    captureButton: document.getElementById("capture-button"),
    closeCamera: document.getElementById("close-camera"),
    accessDialog: document.getElementById("access-dialog"),
    accessForm: document.getElementById("access-form"),
    accessToken: document.getElementById("access-token")
};

let accessToken = null;
let cameraStream = null;
let busy = false;
let uploadedPhotoUrl = null;
elements.status.dataset.readyText = "Ready";

function askForAccessToken()
{
    return new Promise((resolve) => {
        const onSubmit = (event) => {
            event.preventDefault();
            const value = elements.accessToken.value.trim();
            elements.accessToken.value = "";
            elements.accessDialog.close();
            resolve(value || null);
        };
        const onClose = () => resolve(null);

        elements.accessForm.addEventListener("submit", onSubmit, { once: true });
        elements.accessDialog.addEventListener("close", onClose, { once: true });
        elements.accessDialog.showModal();
        elements.accessToken.focus();
    });
}

async function request(path, options)
{
    const requestOptions = options || {};
    let response;
    for (let attempt = 0; attempt < 3; attempt++)
    {
        const headers = new Headers(requestOptions.headers || {});
        if (accessToken)
        {
            headers.set("Authorization", `Bearer ${accessToken}`);
        }
        response = await fetch(path, { ...requestOptions, headers });
        if (response.status !== 401)
        {
            break;
        }
        accessToken = null;
        if (attempt === 2)
        {
            throw new Error("That access token was not accepted.");
        }
        accessToken = await askForAccessToken();
        if (!accessToken)
        {
            throw new Error("An access token is required to connect.");
        }
    }

    const result = await response.json();
    if (!response.ok)
    {
        throw new Error(result.error || "The request could not be completed.");
    }
    return result;
}

function showMessage(message, isError)
{
    elements.message.textContent = message;
    elements.message.hidden = !message;
    elements.message.classList.toggle("is-error", Boolean(isError));
}

function setBusy(isBusy)
{
    busy = isBusy;
    elements.cameraButton.disabled = isBusy;
    elements.fileButton.disabled = isBusy;
    elements.checkoutButton.disabled = isBusy
        || !elements.cartList.querySelector(".cart-row");
    elements.status.textContent = isBusy
        ? "Identifying..." : (elements.status.dataset.readyText || "Ready");
    elements.status.classList.toggle("is-busy", isBusy);
    elements.listingList.querySelectorAll("button").forEach((button) => {
        button.disabled = isBusy;
    });
}

function makeElement(tagName, className, text)
{
    const element = document.createElement(tagName);
    if (className)
    {
        element.className = className;
    }
    if (text !== undefined)
    {
        element.textContent = text;
    }
    return element;
}

function emptyState(text)
{
    return makeElement("p", "empty-state", text);
}

function renderReferenceImage(reference)
{
    const wrapper = makeElement("div", "reference-image");
    const image = document.createElement("img");
    image.src = reference.url;
    image.alt = `Reference photo by ${reference.author}`;
    image.loading = "lazy";
    image.referrerPolicy = "no-referrer";
    image.addEventListener("error", () => {
        image.removeAttribute("src");
        image.alt = "Reference photo unavailable";
    }, { once: true });

    const details = [];
    details.push(`Photo: ${reference.author}`);
    details.push(`License: ${reference.license}`);
    if (reference.organ)
    {
        details.push(`Plant part: ${reference.organ}`);
    }
    wrapper.append(image, makeElement("p", "attribution", details.join("\n")));
    return wrapper;
}

function render(snapshot)
{
    elements.plantList.replaceChildren();
    elements.listingList.replaceChildren();
    elements.cartList.replaceChildren();

    const plants = snapshot.plant || [];
    if (plants.length === 0)
    {
        elements.plantList.append(emptyState("Select or photograph a plant to get started."));
    }
    plants.forEach((plant) => {
        const card = makeElement("article", "plant-result");
        card.append(makeElement("h3", "", `Plant: ${plant.commonName}`));
        card.append(makeElement("p", "scientific-name",
            `Scientific Name: ${plant.scientificName}`));
        card.append(makeElement("p", "confidence",
            `Confidence: ${(plant.confidence * 100).toFixed(1)}%`));
        if (plant.referenceImages && plant.referenceImages.length > 0)
        {
            card.append(renderReferenceImage(plant.referenceImages[0]));
        }
        const care = plant.careText && plant.careText.trim()
            ? plant.careText
            : "Care details are not in the demo catalog.";
        card.append(makeElement("p", "care-text", `Care Instructions: ${care}`));
        elements.plantList.append(card);
    });

    const listings = snapshot.listings || [];
    if (listings.length === 0)
    {
        elements.listingList.append(emptyState(plants.length
            ? "No sample listings for this species."
            : "Identify a plant to see sample listings."));
    }
    listings.forEach((listing) => {
        const row = makeElement("div", "listing-row");
        const info = makeElement("div", "listing-info");
        info.append(makeElement("h3", "", listing.displayName));
        info.append(makeElement("p", "listing-price",
            `$${(listing.priceCents / 100).toFixed(2)}`));

        const addButton = makeElement("button", "button button-primary", "Add Sample Item");
        addButton.type = "button";
        addButton.disabled = busy;
        addButton.addEventListener("click", () => addListing(listing.id));
        row.append(info, addButton);
        elements.listingList.append(row);
    });

    const cart = snapshot.cart || [];
    if (cart.length === 0)
    {
        elements.cartList.append(emptyState("Your cart is empty."));
    }
    cart.forEach((item) => {
        elements.cartList.append(makeElement(
            "div", "cart-row", item.listing.displayName));
    });
    elements.checkoutButton.disabled = busy || cart.length === 0;
}

async function addListing(listingId)
{
    try
    {
        const snapshot = await request("/api/cart/add", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ listingId })
        });
        render(snapshot);
        showMessage("Sample item added to your cart.", false);
    }
    catch (error)
    {
        showMessage(error.message, true);
    }
}

async function checkout()
{
    try
    {
        const result = await request("/api/cart/checkout", { method: "POST" });
        render(result.snapshot);
        showMessage(
            `Demo checkout only; no order or payment was made: ${result.checkedOut.listing.displayName}`,
            false);
    }
    catch (error)
    {
        showMessage(error.message, true);
    }
}

async function identifyImage(image)
{
    if (!image || (image.type && !image.type.startsWith("image/")))
    {
        showMessage("Choose a supported image file.", true);
        return;
    }

    showMessage("", false);
    setBusy(true);
    try
    {
        const snapshot = await request("/api/identify", {
            method: "POST",
            headers: { "Content-Type": image.type || "image/jpeg" },
            body: image
        });
        render(snapshot);
        if (uploadedPhotoUrl)
        {
            URL.revokeObjectURL(uploadedPhotoUrl);
        }
        uploadedPhotoUrl = URL.createObjectURL(image);
        elements.uploadedPhoto.src = uploadedPhotoUrl;
        elements.uploadedCard.hidden = false;
        showMessage("Plant identification complete.", false);
    }
    catch (error)
    {
        showMessage(error.message, true);
    }
    finally
    {
        setBusy(false);
    }
}

function stopCamera()
{
    if (cameraStream)
    {
        cameraStream.getTracks().forEach((track) => track.stop());
        cameraStream = null;
    }
    elements.cameraPreview.srcObject = null;
}

async function openCamera()
{
    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia)
    {
        showMessage(
            "Live camera preview needs a secure page. Use the camera/photo picker instead.",
            false);
        elements.cameraInput.click();
        return;
    }

    try
    {
        cameraStream = await navigator.mediaDevices.getUserMedia({
            audio: false,
            video: { facingMode: { ideal: "environment" } }
        });
        elements.cameraPreview.srcObject = cameraStream;
        elements.cameraDialog.showModal();
    }
    catch (error)
    {
        showMessage(
            "Camera access is unavailable. Allow camera access or select an image instead.",
            true);
    }
}

function takePhoto()
{
    const video = elements.cameraPreview;
    if (!video.videoWidth || !video.videoHeight)
    {
        showMessage("The camera is still starting. Try again in a moment.", true);
        return;
    }
    const canvas = document.createElement("canvas");
    canvas.width = video.videoWidth;
    canvas.height = video.videoHeight;
    canvas.getContext("2d").drawImage(video, 0, 0, canvas.width, canvas.height);
    canvas.toBlob((image) => {
        if (!image)
        {
            showMessage("Unable to capture an image from the camera.", true);
            return;
        }
        elements.cameraDialog.close();
        stopCamera();
        identifyImage(image);
    }, "image/jpeg", 0.92);
}

async function initialize()
{
    try
    {
        const status = await request("/api/status");
        elements.status.dataset.readyText = status.demo ? "Demo mode" : "Live PlantNet";
        elements.status.textContent = elements.status.dataset.readyText;
        const snapshot = await request("/api/snapshot");
        render(snapshot);
        if (status.demo)
        {
            showMessage(status.message, false);
        }
    }
    catch (error)
    {
        elements.status.dataset.readyText = "Unavailable";
        elements.status.textContent = "Unavailable";
        showMessage(error.message, true);
    }
}

elements.cameraButton.addEventListener("click", openCamera);
elements.fileButton.addEventListener("click", () => elements.imageInput.click());
function handleImageSelection(input)
{
    const image = input.files[0];
    if (image)
    {
        identifyImage(image);
    }
    input.value = "";
}
elements.imageInput.addEventListener("change", () => handleImageSelection(elements.imageInput));
elements.cameraInput.addEventListener("change", () => handleImageSelection(elements.cameraInput));
elements.captureButton.addEventListener("click", takePhoto);
elements.closeCamera.addEventListener("click", () => elements.cameraDialog.close());
elements.cameraDialog.addEventListener("close", stopCamera);
elements.checkoutButton.addEventListener("click", checkout);
elements.accessDialog.addEventListener("cancel", () => {
    elements.accessToken.value = "";
});

initialize();
