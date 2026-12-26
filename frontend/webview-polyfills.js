// APIs used by the player that are missing in early Android WebViews.
(() => {
    if (!Object.hasOwn) {
        Object.hasOwn = (object, key) => Object.prototype.hasOwnProperty.call(object, key);
    }

    if (!Object.fromEntries) {
        Object.fromEntries = entries => {
            const object = {};
            for (const [key, value] of entries) {
                Object.defineProperty(object, key, { value, writable: true, enumerable: true, configurable: true });
            }
            return object;
        };
    }

    if (!Element.prototype.replaceChildren) {
        Element.prototype.replaceChildren = function (...children) {
            const fragment = document.createDocumentFragment();
            fragment.append(...children);
            this.textContent = '';
            this.appendChild(fragment);
        };
    }

    if (!Element.prototype.toggleAttribute) {
        Element.prototype.toggleAttribute = function (name, force) {
            const present = arguments.length < 2 ? !this.hasAttribute(name) : Boolean(force);
            if (present) this.setAttribute(name, '');
            else this.removeAttribute(name);
            return present;
        };
    }

    if (!Promise.allSettled) {
        Promise.allSettled = promises => Promise.all(Array.from(promises, promise => Promise.resolve(promise).then(
            value => ({ status: 'fulfilled', value }),
            reason => ({ status: 'rejected', reason }),
        )));
    }

    if (!Promise.prototype.finally) {
        Promise.prototype.finally = function (callback) {
            return this.then(
                value => Promise.resolve(callback()).then(() => value),
                error => Promise.resolve(callback()).then(() => { throw error; }),
            );
        };
    }

    if (!window.AbortController) {
        // Fetch on these WebViews ignores signals. The app can still stop handling an aborted operation.
        window.AbortController = class {
            constructor() {
                this.signal = document.createDocumentFragment();
                this.signal.aborted = false;
            }

            abort() {
                if (this.signal.aborted) return;
                this.signal.aborted = true;
                this.signal.dispatchEvent(new Event('abort'));
            }
        };
    }
})();
